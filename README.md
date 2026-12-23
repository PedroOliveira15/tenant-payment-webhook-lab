# Tenant Payment Webhook Lab

A Java 21 and Spring Boot backend that turns a payment confirmation into a single benefit activation for the right tenant. Six concurrent deliveries of the same signed event produce one receipt and one activation. Two tenants can use the same event and payment IDs independently.

## Verify it

Requires JDK 21 and Maven. The integration suite starts a real HTTP server and uses an isolated, in-memory H2 database. It runs without gateway credentials or a cloud account.

```sh
mvn -B verify
```

| Scenario | What the integration tests assert |
| --- | --- |
| Six concurrent deliveries of one event | One `APPLIED`, five `DUPLICATE_EVENT`, one stored receipt and one activation |
| Two different events for one payment | The second returns `ALREADY_PAID`. There are two receipts and one activation |
| Shared identifiers across two tenants | Both tenants activate independently. The other tenant's secret is rejected with HTTP 401 |
| Amount mismatch | HTTP 422. The payment remains pending with no receipt or activation |
| Malformed payload or unknown payment | HTTP 400 or 404. The seeded payment remains pending and no receipt is recorded |

[Read the HTTP integration tests](src/test/java/br/dev/pedro/tenantpayments/WebhookIntegrationTest.java).

## Run the demo

In PowerShell, from the repository root:

```powershell
$env:ALPHA_WEBHOOK_SECRET = [Guid]::NewGuid().ToString('N')
$env:BETA_WEBHOOK_SECRET = [Guid]::NewGuid().ToString('N')
mvn -B package
$server = Start-Process -FilePath java -ArgumentList '-jar', 'target/tenant-payment-webhook-lab-0.1.0-SNAPSHOT.jar' -PassThru
# Wait for the server to start on 127.0.0.1:8085.
./scripts/demo.ps1
# When finished:
Stop-Process -Id $server.Id
```

A fresh demo database returns `APPLIED → DUPLICATE_EVENT → APPLIED → ALREADY_PAID`. The middle `APPLIED` is from the second tenant, using the first tenant's event ID. The local H2 database stores state under `data/`, so a subsequent demo run finds both payments already paid. The isolated test suite gives repeatable results.

## How one activation is enforced

```mermaid
sequenceDiagram
    participant S as Synthetic sender
    participant A as Spring Boot API
    participant D as Database
    S->>A: Signed payment confirmation
    A->>A: Authenticate the tenant and validate the payload
    A->>D: Start transaction and lock the tenant row
    A->>D: Check payment details and event receipt
    alt First confirmation
        A->>D: Record receipt, mark paid and create benefit access
    else New event for an already-paid payment
        A->>D: Record receipt and keep the existing activation
    else Exact replay
        A->>D: Keep the existing receipt and activation
    end
    D-->>A: Commit
    A-->>S: Return the outcome
```

- **Tenant boundary.** [The webhook endpoint](src/main/java/br/dev/pedro/tenantpayments/WebhookController.java) verifies the HMAC over the raw request bytes with the addressed tenant's secret. [Composite keys and foreign keys](src/main/resources/schema.sql) scope payment, receipt, and benefit records to their tenant.
- **Distinct guarantees.** The receipt key `(tenant_id, event_id)` handles an event replay. The benefit key `(tenant_id, payment_id)` represents the single activation for a payment.
- **Atomic writes.** [The confirmation service](src/main/java/br/dev/pedro/tenantpayments/PaymentConfirmation.java) stores the receipt, payment state and access grant in one transaction. A tenant-row lock keeps competing writes predictable. It also serializes confirmations for unrelated payments inside the same tenant, which limits throughput for busy tenants.

The lab uses synthetic events and its own `X-Demo-Signature` header. The separate [Pix sandbox case study](https://github.com/PedroOliveira15/pix-webhook-demo/blob/main/docs/case-study-en.md) documents an official Mercado Pago sandbox confirmation and the local webhook replay checks that followed.

## Next engineering milestone

Run the same HTTP suite on PostgreSQL with Testcontainers, add tests for transaction rollback and concurrent distinct events for the same payment, and publish the results in GitHub Actions. A subsequent production-oriented pass would add provider-specific verification, managed secret rotation, request limits and operational telemetry.
