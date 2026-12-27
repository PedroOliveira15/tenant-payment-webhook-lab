# Tenant Payment Webhook Lab

**English** · [Português (Brasil)](README.pt-BR.md)

[![Tenant Payment CI](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/actions/workflows/ci.yml/badge.svg?branch=main&event=push)](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/actions/workflows/ci.yml)

**Can a slow payment block another customer at the same store?** I paused one activation inside PostgreSQL. With the original Java 21 and Spring Boot service, the second order waited. With two updated instances, it completed before the first transaction resumed.

At one store, I delayed 64 activations by 60 ms each. For the **448 other orders** in that store, the median of four local p95 response times went from **161.7 to 23.2 ms**. A second series measured **310.7 to 54.6 ms**. Both series include controls without added delays.

[Measurements](docs/concurrency/README.md) · [Design decision](docs/adr/0001-payment-concurrency.md) · [Two-process demo](#two-jvms-and-a-real-upgrade) · [Tests](#2-verify-it)

## How one activation is enforced

```mermaid
flowchart TD
    A["Authenticate the raw webhook for this tenant"] --> B["Share the tenant guard, lock the payment"]
    B --> C["Validate amount and currency"]
    C --> D{"Claim tenant + event ID"}
    D -->|Claimed| E{"Already paid?"}
    D -->|Conflict| F{"Receipt belongs to this payment?"}
    F -->|Yes| G["DUPLICATE_EVENT"]
    F -->|No| H["HTTP 409, roll back"]
    E -->|Yes| I["Commit new receipt, ALREADY_PAID"]
    E -->|No| J["Commit receipt + payment + access, APPLIED"]
```

- [Authentication](src/main/java/br/dev/pedro/tenantpayments/WebhookController.java) checks the raw body with the addressed tenant’s key. Different tenants can reuse event and payment IDs independently.
- [The transaction](src/main/java/br/dev/pedro/tenantpayments/PaymentConfirmation.java) protects two identities. A payment row orders updates for that payment. The [unique receipt key](src/main/resources/db/migration/V1__tenant_payments.sql) lets only one order claim an event within the store.
- **When an old writer is present**, the shared tenant guard keeps its receipt check safe. The concurrency benefit depends on completing the upgrade.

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

Check that Maven uses Java 21. Look for `BUILD SUCCESS` and **13 passing JUnit tests**. Maven writes the test report to `target/surefire-reports/`.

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
| Held activation | A different order at the same store and a second store finish before release |
| Two payments claim one event | The loser gets HTTP 409, stays pending and has no grant |
| The same race in reverse | Either payment can win while the other remains pending |
| The first claimant rolls back | The waiting writer acquires the event and activates once |
| Two events for a payment held open | PostgreSQL shows a wait on that payment row |

[Read the HTTP integration tests](src/test/java/br/dev/pedro/tenantpayments/WebhookIntegrationTest.java).

### Check the packaged JAR (optional)

The [GitHub Actions workflow](.github/workflows/ci.yml) runs on pushes and pull requests to `main`. You can also run it manually. The build fails if Maven finds no tests. After the build, use **PowerShell 7.4 or later** to repeat the package check.

```sh
pwsh -NoProfile -NonInteractive -File ./scripts/verify-package.ps1
```

The [script](scripts/verify-package.ps1) uses the same [pinned PostgreSQL 17 image](src/test/resources/postgres-image.txt) as Testcontainers. It generates temporary credentials, starts the API and a disposable database on random loopback ports, and stops both afterwards. It leaves the Compose volume untouched.

Expect `APPLIED → DUPLICATE_EVENT → APPLIED → ALREADY_PAID`. An independent SQL check must find **three receipts in total and one activation per tenant** across two paid payments.

### Two JVMs and a real upgrade

Use a **full Git clone**, JDK 21, Maven 3.9+, PowerShell 7.4+ and Docker running Linux containers. From the repository root, run the following command.

```sh
pwsh -NoProfile -NonInteractive -File ./scripts/concurrency.ps1
```

Expect five `PASS | compatibility` lines for A/A, A/B, B/B, B/A and A/A. A is the original code. B is the checked-out commit. Only B/B should print `APPLIED_BEFORE_RELEASE` for the second payment in the same store. The last step verifies 15 payments and 30 replays. The [recorded run](docs/concurrency/rollout.txt) contains 90 replays across all five stages.

### Check the measurements or run a new benchmark

Python 3.10+ can verify the published evidence in a ZIP or clone with its standard library. On Windows use `python` in place of `python3` if needed.

```sh
python3 -B -m unittest discover -s scripts -p "test_*.py"
python3 -B scripts/check_benchmark.py docs/concurrency/results.json
python3 -B scripts/plot_benchmark.py docs/concurrency/results.json --check docs/concurrency/latency.svg
```

Expect **21 Python tests**, four summaries and a chart check. To collect new timings, use the same prerequisites as the two-JVM exercise plus Python. The comparison builds two pinned revisions and can take several minutes. Use `-Python /path/to/python` to select an interpreter.

```sh
pwsh -NoProfile -NonInteractive -File ./scripts/concurrency.ps1 -Benchmark
```

Look for 16 `PASS | pair` lines and the `Verified results` path. Open `results.json`, `summary.json` and `latency.svg` there. Save files you want to keep before the next Maven clean. Both exercises use synthetic events, random loopback ports and an isolated temporary database. They require no cloud or payment-provider accounts. See [experimental limits](docs/concurrency/README.md#limits).

## 3. Run the demo

Open PowerShell 7.4+ (`pwsh` on macOS and Linux) in the same directory. The `demo` profile loads two synthetic payments. The app uses port 8085 and the database uses 55432. If you are running the Pix Webhook Demo, stop its database with `docker compose stop` in that project's directory first.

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
$options = @{}
if ($IsWindows) { $options.WindowStyle = 'Hidden' }
$server = Start-Process -FilePath $java -ArgumentList '-jar', 'target/tenant-payment-webhook-lab-0.1.0-SNAPSHOT.jar', '--spring.profiles.active=demo' -PassThru @options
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

## Security and deployment boundaries

- The API and the Compose database port bind to loopback. The Java service requires two distinct webhook secrets of at least 32 bytes, supplied through the environment. The endpoint limits bodies to 16 KiB even when the client omits the length.
- Failed persistence returns a generic HTTP 500. The application logs the exception type without the SQL details or webhook data. The demo profile is the only runtime profile that loads the synthetic fixtures.
- Before exposing a gateway endpoint, use its official signature and freshness contract, managed secret rotation, TLS and rate limits. Use a dedicated non-owner application database role and a separate migration role. The Compose credentials and access model are for local development.
- Access is a local SQL row. External benefit providers need their own idempotency contract. The [Pix sandbox case study](https://github.com/PedroOliveira15/pix-webhook-demo/blob/main/docs/case-study-en.md) covers a separate gateway example.
