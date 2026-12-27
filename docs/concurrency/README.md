# Does one slow benefit activation delay other checkouts?

**English** · [Português (Brasil)](README.pt-BR.md) · [Project home](../../README.md) · [Decision record](../adr/0001-payment-concurrency.md)

**It did when the service locked the whole merchant.** I paused one benefit insert in PostgreSQL. In the old build (A), a separate payment at the same store waited for the first transaction. With two instances of the new build (B), the second order committed while the first was still paused. [Reverting either node](#hold-one-transaction-open-and-reverse-the-upgrade) brought back the wait without duplicating an activation.

I then added 60 ms to each of 64 activations at store Alpha. The other **448 orders at Alpha** had a median p95 of **161.7 ms on A and 23.2 ms on B**. A second series measured **310.7 ms and 54.6 ms**. B had the lower p95 in 8 of eight delayed pairs. All **24,576 measured requests** across both series matched the receipt, payment and benefit in PostgreSQL. The [controls varied widely](#limits), so the magnitude of the improvement depends on the environment.

![Response time for the same 448 Alpha orders in four pairs. Median p95 with delays went from 161.7 to 23.2 ms. Without delays it went from 66.0 to 19.8 ms.](latency.svg)

## Results on one development machine

Each run sent 768 signed webhooks to two Java processes. The first table in each series shows **p95 / p99 in milliseconds** for the 448 unselected orders, all 512 Alpha orders and all 256 Beta orders. Throughput covers both stores. “Tenant waits” is the percentage of database samples with a lock wait in the merchant lookup. The second table shows the **p95 for those same 448 orders** in every pair. Columns always read A → B even when B ran first.

### First series

[Individual requests and lock samples](results.json) · [Summary with all 16 runs](summary.json) · [Chart](latency.svg)

| Mode | Build | Alpha 448 | Alpha 512 | Beta 256 | req/s | Tenant waits |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Delay | A | **161.7 / 175.0** | 162.8 / 175.7 | 29.6 / 39.0 | 119.4 | 99.4% |
| Delay | B | **23.2 / 29.0** | 71.4 / 79.7 | 23.4 / 29.4 | 634.1 | 0.0% |
| Control | A | **66.0 / 105.6** | 67.6 / 104.8 | 44.3 / 64.3 | 272.6 | 98.9% |
| Control | B | **19.8 / 27.1** | 19.8 / 25.3 | 19.3 / 27.6 | 1007.4 | 0.0% |

| Pair | Build order | Delay, A → B (ms) | Control, A → B (ms) |
| --- | --- | ---: | ---: |
| 1 | A, B | 356.5 → 40.8 | 356.6 → 29.6 |
| 2 | B, A | 155.8 → 33.2 | 40.0 → 27.0 |
| 3 | A, B | 155.9 → 13.3 | 49.8 → 12.7 |
| 4 | B, A | 167.6 → 9.7 | 82.1 → 12.6 |

### Repeat with a new database and fresh JVMs

[Individual requests and lock samples](repeat-results.json) · [Summary with all 16 runs](repeat-summary.json) · [Chart](repeat-latency.svg)

| Mode | Build | Alpha 448 | Alpha 512 | Beta 256 | req/s | Tenant waits |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Delay | A | **310.7 / 820.5** | 320.6 / 824.2 | 112.6 / 156.0 | 53.1 | 99.5% |
| Delay | B | **54.6 / 73.4** | 90.7 / 108.0 | 56.0 / 70.8 | 331.5 | 0.0% |
| Control | A | **794.8 / 1053.1** | 796.1 / 1052.5 | 185.2 / 419.1 | 58.2 | 99.5% |
| Control | B | **56.0 / 72.1** | 55.9 / 72.9 | 55.9 / 72.4 | 367.5 | 0.0% |

| Pair | Build order | Delay, A → B (ms) | Control, A → B (ms) |
| --- | --- | ---: | ---: |
| 1 | A, B | 320.5 → 45.3 | 1370.3 → 68.6 |
| 2 | B, A | 959.2 → 38.1 | 1528.8 → 57.1 |
| 3 | A, B | 300.9 → 66.5 | 219.3 → 55.0 |
| 4 | B, A | 228.7 → 63.8 | 219.4 → 42.4 |

## Why the second checkout waited

In the [original code](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/commit/c910e7483ee5225b98e6c6f2b2f36b8430e8ed79), one transaction held the merchant row exclusively until it finished writing a benefit. [The change](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/compare/c910e7483ee5225b98e6c6f2b2f36b8430e8ed79...7d81d40cb533a04c43a07f8cd0951331eea7c5f1) lets current writers share that guard. It serializes updates to one payment and relies on the unique merchant/event key when two different payments claim the same event. [ADR 0001](../adr/0001-payment-concurrency.md) explains the extra read after a conflict and why a mixed deployment still needs the guard.

### Hold one transaction open and reverse the upgrade

The [compatibility probe](../../src/test/java/br/dev/pedro/lab/Compatibility.java) holds a test-only advisory lock. When node 0 reaches the benefit insert, a trigger waits for that lock. The probe verifies the actual blocker with `pg_blocking_pids`, sends a different payment to node 1 and inspects the committed rows before releasing the first request. This gives an ordering check independent of a latency threshold.

| Node 0 / node 1 | Second order at the same merchant | Other merchant | Replays checked |
| --- | --- | --- | ---: |
| A / A | Waited on `FOR UPDATE` | Completed before release | 6 |
| A / B | Waited on `FOR KEY SHARE` | Completed before release | 12 |
| B / B | **Completed before release** | Completed before release | 18 |
| B / A | Waited on `FOR UPDATE` | Completed before release | 24 |
| A / A | Waited on `FOR UPDATE` | Completed before release | 30 |

[Recorded output](rollout.txt) · [JUnit scenarios](../../src/test/java/br/dev/pedro/tenantpayments/WebhookIntegrationTest.java)

All five stages used one disposable database. Each added three payments and replayed every event to both nodes. All 90 replays returned `DUPLICATE_EVENT`. The final check found one matching receipt and one benefit for each of the 15 paid orders, including those written by B. For this exercise B was `3e1b436`, with the same application sources as benchmark B. CI repeats the compatibility sequence with the checked-out revision, so future changes must still read old receipts.

## How to reproduce the comparison

Use a full [Git clone](../../README.md#1-download-the-project) and the [local prerequisites](../../README.md#two-jvms-and-a-real-upgrade). Run these commands at the repository root. The second command also needs Python 3.10+. Run it twice for two series.

```sh
pwsh -NoProfile -NonInteractive -File ./scripts/concurrency.ps1
pwsh -NoProfile -NonInteractive -File ./scripts/concurrency.ps1 -Benchmark
```

The [launcher](../../scripts/concurrency.ps1) prints the output directory under `target/`. A new run leaves the two published series untouched. The [CI jobs](../../.github/workflows/ci.yml) validate both archives and run a fresh comparison. They check correctness and measurement integrity without requiring a speedup.

1. **Freeze the application.** Build `pom.xml` and `src/main` from `c910e74` (A) and `7d81d40` (B). The [test harness](../../src/test/java/br/dev/pedro/lab/Experiment.java) stays outside the executable JAR. Local runs used Windows, JDK 21.0.2, Maven 3.9.11 and [PostgreSQL 17.12](../../src/test/resources/postgres-image.txt) in Docker with temporary in-memory data. Both Spring Boot JVMs use loopback, `ActiveProcessorCount=2`, a 128–256 MiB heap and at most eight pool connections each.
2. **Balance order.** Four pairs run A/B, B/A, A/B, B/A. Start two fresh application processes per version per pair. Run two normal warm-ups before timing. Pairs 1 and 4 run normal first, pairs 2 and 3 delayed first. Reset payment fixtures before every workload. A series uses one database, 16 measured runs and 16 excluded warm-ups of 768 requests each.
3. **Set the workload before timing.** The [client](../../src/test/java/br/dev/pedro/lab/Workload.java) pre-signs all webhooks. Eight sequential lanes serve Alpha, four serve Beta. Each sends 64 distinct orders, one outstanding at a time. Even and odd lanes target different nodes. Both merchants reuse the same numeric ID range where it overlaps.
4. **Inject a known delay.** A [test-only trigger](../../src/test/java/br/dev/pedro/lab/BenchmarkData.java) looks up Alpha payments before inserting a benefit. In delayed runs it calls `pg_sleep(0.060)` for 64 IDs, rotating the selected lane every step. SQL verifies one trigger hit per selected ID. The control has an empty delay table. The same 448 **unselected** IDs form `alphaFast` in both modes, including any slow responses. Beta never receives an injected delay.
5. **Reconcile the outcomes.** Each measured request must return HTTP 200 and `APPLIED`. A SQL join verifies the matching receipt, paid state and single grant for every scheduled key. Missing, duplicated or unexpected effects reject the run. The high-volume workload uses distinct orders. Separate integration tests cover replays, conflicting claims and a failed winner.

### Read the raw data

`rows` contains `[store, payment, node, startUs, endUs, HTTP, outcome, matchingReceipt, paid, activated]`. Store 0 is Alpha and 1 is Beta. The last three fields are checks against SQL. The [offline verifier](../../scripts/check_benchmark.py) checks those recorded values. Rerun the experiment to query a live database.

Client time runs from send to decoded reply using a monotonic clock. It includes local HTTP and scheduling. Signing, fixture setup and reconciliation are outside that interval. Throughput is 768 divided by seconds from the common start to the last reply. Per-run percentiles use nearest rank. Each table cell is the median of four run-level values, calculated separately for each version and mode. No requests are pooled across runs.

`samples` contains `[elapsedUs, waitingOnLocks, waitingInTenantSelect]`. The observer checks both applications in `pg_stat_activity` before, during and after the workload, waiting about 10 ms between queries. The last column counts active lock waiters whose query starts with `SELECT id FROM tenant`. The reported percentage is the share of snapshots containing at least one such waiter across both merchants. Sampling can miss short waits. The barrier exercise above identifies the blocker directly.

## Limits

The observed effect varied. For the other 448 orders in the delayed workload, the p95 ranges were **155.8–356.5 ms on A** and **9.7–40.8 ms on B** in the first series. On repeat, the ranges were **228.7–959.2 ms on A** and **38.1–66.5 ms on B**. I retained all runs, including an important reversal. In series two the original writer's **control was slower than its delayed workload** (794.8 vs 310.7 ms). Even Beta, with no injected delay, had a p95 range of 72.0–585.0 ms on A during that delayed series. These measurements cannot isolate the contribution of the 60 ms delay or predict a fixed speedup. The ordering test provides the direct evidence that an unrelated order can progress.

This closed workload slows down when a response takes longer. It cannot predict production capacity or tail latency at a fixed arrival rate. The two JVMs, the load generator and PostgreSQL shared a development machine. Temporary storage excludes a production disk durability test. The benefit is one SQL row. The results cover neither a remote provider nor an external side effect. All traffic was synthetic. No AWS account, gateway token or live funds were involved.
