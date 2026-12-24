# Tenant Payment Webhook Lab

[![Tenant Payment CI](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/actions/workflows/ci.yml/badge.svg?branch=main&event=push)](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/actions/workflows/ci.yml)

A Java 21, Spring Boot, and PostgreSQL backend that turns a payment confirmation into a single benefit activation for the right tenant. Six concurrent deliveries of the same signed event produce one receipt and one activation. Two tenants can use the same event and payment IDs independently.

## 1. Download the project

[Download the ZIP](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/archive/refs/heads/main.zip), extract it and open the `tenant-payment-webhook-lab-main` directory in a terminal. If you use Git, run these commands instead.

```sh
git clone https://github.com/PedroOliveira15/tenant-payment-webhook-lab.git
cd tenant-payment-webhook-lab
```

## 2. Verify it

Install JDK 21, Maven 3.9+ and Docker with Compose v2. Start Docker and run each command in the directory containing `pom.xml`. The first build downloads dependencies and container images. The integration suite starts a real HTTP server and an isolated PostgreSQL 17 container. Flyway applies the same schema used by the app. The tests require no gateway credentials or cloud account.

```sh
java -version
mvn -version
docker info
docker compose version
mvn -B -ntp -C "-DfailIfNoTests=true" clean verify
```

Check that Maven uses Java 21. Look for `BUILD SUCCESS` and **8 passing tests**. Maven writes the test report to `target/surefire-reports/`.

| Scenario | What the integration tests assert |
| --- | --- |
| Six concurrent deliveries of one event | One `APPLIED`, five `DUPLICATE_EVENT`, one stored receipt and one activation |
| Two different events for one payment | The second returns `ALREADY_PAID`. There are two receipts and one activation |
| Two concurrent, distinct events for one payment | One `APPLIED`, one `ALREADY_PAID`, two receipts and one activation |
| Database failure during activation | HTTP 500. Receipt and payment changes roll back. The same event then succeeds on retry |
| Oversized request, with or without a declared length | HTTP 413. The payment remains pending, with no receipt or activation |
| Shared identifiers across two tenants | Both tenants activate independently. The other tenant's secret is rejected with HTTP 401 |
| Amount mismatch | HTTP 422. The payment remains pending with no receipt or activation |
| Malformed payload or unknown payment | HTTP 400 or 404. The seeded payment remains pending and no receipt is recorded |

[Read the HTTP integration tests](src/test/java/br/dev/pedro/tenantpayments/WebhookIntegrationTest.java).

### Check the packaged JAR (optional)

The [GitHub Actions workflow](.github/workflows/ci.yml) runs on pushes and pull requests to `main`. You can also run it manually. The build fails if Maven finds no tests. After the build, use **PowerShell 7.4 or later** to repeat the package check.

```sh
pwsh -NoProfile -NonInteractive -File ./scripts/verify-package.ps1
```

The [script](scripts/verify-package.ps1) uses the same [pinned PostgreSQL 17 image](src/test/resources/postgres-image.txt) as Testcontainers. It generates temporary credentials, starts the API and a disposable database on random loopback ports, and stops both afterwards. It leaves the Compose volume untouched.

Expect `APPLIED → DUPLICATE_EVENT → APPLIED → ALREADY_PAID`. An independent SQL check must find **three receipts in total and one activation per tenant** across two paid payments.

## 3. Run the demo

Open PowerShell 7.2+ (`pwsh` on macOS and Linux) in the same directory. The `demo` profile loads two synthetic payments. The app uses port 8085 and the database uses 55432. If you are running the Pix Webhook Demo, stop its database with `docker compose stop` in that project's directory first.

Use a password dedicated to this local database. Keep it for subsequent runs because Compose persists the database volume. The webhook secrets only need to exist during this PowerShell session.

```powershell
$env:LAB_DB_PASSWORD = Read-Host 'Local PostgreSQL password' -MaskInput
$env:ALPHA_WEBHOOK_SECRET = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
$env:BETA_WEBHOOK_SECRET = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
$env:SPRING_DATASOURCE_URL = 'jdbc:postgresql://127.0.0.1:55432/tenant_lab'
$env:SPRING_DATASOURCE_USERNAME = 'tenant_lab'
$env:SPRING_DATASOURCE_PASSWORD = $env:LAB_DB_PASSWORD
docker compose up -d --wait
```

Start the JAR built in step 2. Set `JAVA_HOME` to the JDK 21 directory if needed. Use the same PowerShell window for each block so the app and the demo script share the two keys.

```powershell
$java = if ($IsWindows) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { Join-Path $env:JAVA_HOME 'bin/java' }
$server = Start-Process -FilePath $java -ArgumentList '-jar', 'target/tenant-payment-webhook-lab-0.1.0-SNAPSHOT.jar', '--spring.profiles.active=demo' -PassThru
```

Wait for the server to start on `127.0.0.1:8085`, then run the script.

```powershell
./scripts/demo.ps1
```

On a fresh database, the demo returns `APPLIED → DUPLICATE_EVENT → APPLIED → ALREADY_PAID`. The second `APPLIED` is from the other tenant, using the first tenant's event ID. The Compose volume retains payment state between runs, so subsequent runs find both payments paid. The automated integration suite starts with a clean database.

## 4. Stop the demo

```powershell
if (!$server.HasExited) { Stop-Process -Id $server.Id }
docker compose stop
```

Close this PowerShell session to discard the temporary environment variables. Run step 2 again whenever you want an isolated database for the tests.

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

- **Tenant boundary.** [The webhook endpoint](src/main/java/br/dev/pedro/tenantpayments/WebhookController.java) verifies the HMAC over the raw request bytes with the addressed tenant's secret. [Composite keys and foreign keys](src/main/resources/db/migration/V1__tenant_payments.sql) scope payment, receipt, and benefit records to their tenant.
- **Distinct guarantees.** The receipt key `(tenant_id, event_id)` handles an event replay. The benefit key `(tenant_id, payment_id)` represents the single activation for a payment.
- **Atomic writes.** [The confirmation service](src/main/java/br/dev/pedro/tenantpayments/PaymentConfirmation.java) stores the receipt, payment state and access grant in one transaction. A tenant-row lock keeps competing writes predictable. It also serializes confirmations for unrelated payments inside the same tenant, which limits throughput for busy tenants.

The lab uses synthetic events and its own `X-Demo-Signature` header. The separate [Pix sandbox case study](https://github.com/PedroOliveira15/pix-webhook-demo/blob/main/docs/case-study-en.md) documents an official Mercado Pago sandbox confirmation and the local webhook replay checks that followed.

## Security and deployment boundaries

- The API and the Compose database port bind to loopback. The Java service requires two distinct webhook secrets of at least 32 bytes, supplied through the environment. The endpoint limits bodies to 16 KiB even when the client omits the length.
- Failed persistence returns a generic HTTP 500. The application logs the exception type without the SQL details or webhook data. The demo profile is the only runtime profile that loads the synthetic fixtures.
- Before exposing a gateway endpoint, use its official signature and freshness contract, managed secret rotation, TLS and rate limits. Use a dedicated non-owner application database role and a separate migration role. The Compose credentials and access model are for local development.
