package br.dev.pedro.lab;

import java.net.http.HttpRequest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.MICROSECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

/** A fixed-depth closed workload. Sign all requests before the start barrier. */
final class Workload {
    static final int DEPTH = 64;
    static final int LANES = 12;

    record Item(int shop, int id, int node) {
        String tenant() { return shop == 0 ? "alpha" : "beta"; }
        String payment() { return "pay-" + id; }
        String event() { return "event-" + id; }
        boolean selected() { return shop == 0 && (id - 1) % 8 == ((id - 1) / 8) % 8; }
    }

    record Request(Item item, HttpRequest http) {}
    record Result(Item item, long start, long end, LabClient.Reply reply) {}
    record Capture(List<Result> responses, List<long[]> samples) {}

    private final LabClient client;
    private final List<List<Request>> lanes = new ArrayList<>();

    Workload(LabClient client) {
        this.client = client;
        for (int n = 0; n < LANES; n++) {
            int shop = n < 8 ? 0 : 1;
            int width = shop == 0 ? 8 : 4;
            var requests = new ArrayList<Request>();
            for (int tick = 0; tick < DEPTH; tick++) {
                var item = new Item(shop, 1 + tick * width + n % width, n % 2);
                requests.add(new Request(item,
                        client.request(item.node(), item.tenant(), item.payment(), item.event())));
            }
            lanes.add(requests);
        }
    }

    List<Item> items() {
        return lanes.stream().flatMap(List::stream).map(Request::item).toList();
    }

    private List<Result> send(List<Request> lane, long origin) throws Exception {
        var results = new ArrayList<Result>(DEPTH);
        for (var request : lane) {
            long start = elapsed(origin);
            var reply = client.send(request.http()).get(16, TimeUnit.SECONDS);
            long end = elapsed(origin);
            LabClient.expect(reply, 200, "APPLIED");
            results.add(new Result(request.item(), start, end, reply));
        }
        return results;
    }

    private static long elapsed(long origin) {
        return NANOSECONDS.toMicros(System.nanoTime() - origin);
    }

    Capture run(Connection observer) throws Exception {
        if (!observer.getAutoCommit()) throw new IllegalArgumentException("Need fresh activity snapshots");
        try (var monitor = observer.prepareStatement("""
                SELECT count(*), count(*) FILTER (WHERE lower(btrim(query)) LIKE 'select id from tenant %')
                FROM pg_stat_activity
                WHERE datname = current_database() AND state = 'active' AND wait_event_type = 'Lock'
                  AND application_name IN ('payments_node_0','payments_node_1')
                """);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            // One outstanding HTTP request per lane. Do not compensate for slow replies.
            var ready = new CountDownLatch(LANES);
            var start = new CountDownLatch(1);
            var finished = new CountDownLatch(LANES);
            var origin = new AtomicLong();
            var jobs = new ArrayList<Future<List<Result>>>();
            var samples = new ArrayList<long[]>();
            try {
                for (var lane : lanes) {
                    jobs.add(pool.submit(() -> {
                        ready.countDown();
                        try {
                            if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Start timeout");
                            return send(lane, origin.get());
                        } finally {
                            finished.countDown();
                        }
                    }));
                }
                if (!ready.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Incomplete client pool");
                samples.add(snapshot(monitor, 0));
                origin.set(System.nanoTime());
                start.countDown();
                while (!finished.await(10, TimeUnit.MILLISECONDS)) {
                    long us = elapsed(origin.get());
                    if (us > MICROSECONDS.convert(90, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Load did not finish within 90 s");
                    }
                    samples.add(snapshot(monitor, us));
                }
                samples.add(snapshot(monitor, elapsed(origin.get())));
                var results = new ArrayList<Result>();
                for (var job : jobs) results.addAll(job.get());
                results.sort(Comparator.comparingInt((Result r) -> r.item().shop()).thenComparingInt(r -> r.item().id()));
                return new Capture(results, samples);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private static long[] snapshot(PreparedStatement monitor, long us) throws SQLException {
        try (var row = monitor.executeQuery()) {
            if (!row.next()) throw new IllegalStateException("Missing pg_stat_activity");
            return new long[]{us, row.getLong(1), row.getLong(2)};
        }
    }
}
