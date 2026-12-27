# ADR 0001 · Coordinate payment confirmations at two different keys

Accepted · 27 December 2026 · [Issue 1](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/issues/1) · [Original writer](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/blob/c910e7483ee5225b98e6c6f2b2f36b8430e8ed79/src/main/java/br/dev/pedro/tenantpayments/PaymentConfirmation.java) · [Compatible writer](../../src/main/java/br/dev/pedro/tenantpayments/PaymentConfirmation.java)

## What must stay true

A merchant receives signed confirmations for unrelated orders. An activation can be slow. Another customer should be able to finish checkout while that activation is pending.

The [database keys](../../src/main/resources/db/migration/V1__tenant_payments.sql) describe two different identities. An event belongs to a single payment within a tenant. A payment can receive several different events, but grants one benefit. Different tenants can reuse both IDs. A successful response must describe committed state.

The original writer A used an exclusive row lock on the tenant, then read the receipt before inserting it. This is sound for a small demo. It also puts every confirmation for that merchant behind one transaction. Simply removing the tenant lock would leave a race between the old lookup and insert.

## Decision

Writer B performs these operations, in order, in one PostgreSQL `READ COMMITTED` transaction.

1. Take `FOR KEY SHARE` on the addressed tenant. Other B writers can pass. A still takes `FOR UPDATE` on that row, so old and new receipt writers cannot overlap for the same tenant while a rollout is in progress.
2. Lock the existing payment by `(tenant_id, payment_id)` using `FOR UPDATE`. Verify the amount and currency before reserving anything. A second confirmation for that payment waits for a committed or rolled-back outcome.
3. Claim the receipt with `INSERT ... ON CONFLICT (tenant_id, event_id) DO NOTHING`. The unique index arbitrates concurrent claims from **different** payments. Only this specific conflict is handled.
4. If no row was inserted, read the receipt in a **separate statement**. PostgreSQL can decline an insert because of a transaction that was invisible to the original statement. At this isolation level the next statement can see the committed winner. A matching payment is a replay. A different payment yields HTTP 409. If the first writer aborts, the waiter can insert instead.
5. A new receipt for an already paid order commits without another grant. Otherwise update the payment and insert one access row. Both writes and the claim roll back together if activation fails.

The lock compatibility and statement snapshot rules follow PostgreSQL 17 [row locks](https://www.postgresql.org/docs/17/explicit-locking.html#LOCKING-ROWS) and [Read Committed](https://www.postgresql.org/docs/17/transaction-iso.html#XACT-READ-COMMITTED).

| Two requests in one tenant | Ordering mechanism | Final result after success |
| --- | --- | --- |
| Same payment and event | Payment row, then existing receipt | One grant and one receipt. The replay returns `DUPLICATE_EVENT`. |
| Same payment, different events | Payment row | One grant and two receipts. The second response is `ALREADY_PAID`. |
| Different payments, same event | Unique tenant/event index | One winner. The other order remains pending and receives HTTP 409. |
| Different payments and events | Shared tenant guard, independent rows | Both may progress on B/B. |
| First claim fails before commit | PostgreSQL releases the aborted claim | A waiting valid writer can win. The failed payment remains pending. |

## What the alternative would cost

- Keeping A avoids a more subtle concurrency protocol. It is a reasonable choice if updates really maintain a tenant-wide invariant or contention is negligible.
- A per-payment lock alone cannot resolve a reused event across orders. A plain insert would turn a predictable conflict into a database error.
- A JVM mutex would coordinate only one process. Another lock service would introduce a second failure domain for data already protected by PostgreSQL.
- Removing the shared guard could be considered only after retiring all old writers, including rollback images. It is deliberately retained here.

## Release and reversal

There is no schema migration. A and B use the same HTTP contract, receipt index and transaction boundaries. Upgrade one process at a time. Expect same-merchant blocking in both mixed stages. Only claim improved independence after both processes are B. Reverting either image restores the old contention behavior. Keep all receipts and benefit rows.

Stop the release on a repeated grant, a missing receipt, a paid loser, an unexpected error or a valid replay that cannot be recognized. For a real rollout, also set service-specific limits for tail latency, connection pool saturation and lock waits against a real workload. Test a rollback with those limits before exposing traffic.

## Assumptions and limits

Each transaction changes one payment. All writers must honor the same lock order. Treat receipts as immutable throughout the replay window. A cleanup worker that deletes a winning receipt between statements would require a retention protocol. A future batch operation or a merchant-wide credit limit needs its own concurrency design.

The benefit in this lab is a SQL row. An irreversible network call would need a durable delivery mechanism and idempotency at the receiver. The [measured wait](../concurrency/README.md) is synthetic and local. The experiment makes no claim about real payment-provider throughput.
