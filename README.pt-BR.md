# Tenant Payment Webhook Lab

[English](README.md) · **Português (Brasil)**

[![Tenant Payment CI](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/actions/workflows/ci.yml/badge.svg?branch=main&event=push)](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/actions/workflows/ci.yml)

**Uma cobrança lenta precisa atrasar outra compra da mesma loja?** Pausei a ativação de um benefício no PostgreSQL. Com o serviço original, o segundo pedido esperou. Com duas instâncias da nova versão em Java 21 e Spring Boot, a segunda compra terminou enquanto a primeira continuava pausada.

Em uma loja, acrescentei 60 ms à ativação de 64 pedidos. Nos **outros 448 pedidos** da loja, a mediana do p95 de quatro rodadas locais passou de **161,7 para 23,2 ms**. Na repetição, passou de **310,7 para 54,6 ms**. A comparação inclui os oito pares e o controle sem atraso.

[Entenda a medição](docs/concurrency/README.pt-BR.md) · [Decisão de arquitetura em inglês](docs/adr/0001-payment-concurrency.md) · [Execução com duas instâncias](#duas-instâncias-e-reversão) · [Resultados salvos](docs/concurrency/summary.json)

## Como a confirmação funciona

O [endpoint](src/main/java/br/dev/pedro/tenantpayments/WebhookController.java) verifica a assinatura HMAC sobre os bytes recebidos com a chave da loja indicada na URL. Duas lojas podem usar os mesmos IDs sem compartilhar efeitos.

A [transação](src/main/java/br/dev/pedro/tenantpayments/PaymentConfirmation.java) separa duas responsabilidades. O bloqueio da cobrança impede que duas confirmações concorrentes liberem o mesmo benefício. A chave única do recibo impede que o mesmo evento pague duas cobranças da loja.

| Situação | Resultado |
| --- | --- |
| Primeira confirmação válida | `APPLIED`. O recibo, a baixa e o benefício são gravados na mesma transação. |
| Mesmo evento e mesma cobrança | `DUPLICATE_EVENT`. O recibo é reaproveitado. |
| Novo evento para cobrança paga | `ALREADY_PAID`. O novo recibo é salvo sem duplicar o benefício. |
| Evento já vinculado a outra cobrança válida | HTTP 409. A outra cobrança continua pendente. |
| Ativação falha antes da confirmação | A transação é desfeita. Um concorrente válido pode assumir o evento. |

## 1. Baixe o projeto

O [ZIP](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/archive/refs/heads/main.zip) permite executar os testes do código atual e verificar as evidências. Para comparar os dois commits e reproduzir a atualização, faça um clone completo com Git.

```sh
git clone https://github.com/PedroOliveira15/tenant-payment-webhook-lab.git
cd tenant-payment-webhook-lab
```

## 2. Execute os testes

Instale JDK 21, Maven 3.9+ e Docker com contêineres Linux. Para a demonstração manual, use também o Compose v2. Confira no terminal se o Maven usa Java 21. Execute os comandos na pasta do `pom.xml`. A primeira execução baixa as dependências e imagens públicas necessárias.

```sh
java -version
mvn -version
docker info
docker compose version
mvn -B -ntp -C "-DfailIfNoTests=true" clean verify
```

Espere **13 testes JUnit aprovados** e `BUILD SUCCESS`. O Testcontainers inicia o PostgreSQL 17 isolado, o Flyway cria o esquema e os testes usam requisições HTTP assinadas. A [suíte](src/test/java/br/dev/pedro/tenantpayments/WebhookIntegrationTest.java) verifica duplicatas, eventos distintos, isolamento, limites do corpo, valores inválidos, falha de ativação e disputas entre cobranças. Os relatórios ficam em `target/surefire-reports/`.

Para testar também o JAR empacotado em portas locais aleatórias, use PowerShell 7.4+ após a compilação. Espere três recibos em duas lojas e um benefício por loja.

```sh
pwsh -NoProfile -NonInteractive -File ./scripts/verify-package.ps1
```

### Duas instâncias e reversão

Em um clone completo, use as ferramentas do passo 2 e PowerShell 7.4+. A versão A é a original e B é o commit atual.

```sh
pwsh -NoProfile -NonInteractive -File ./scripts/concurrency.ps1
```

Espere cinco linhas `PASS | compatibility` nas etapas A/A, A/B, B/B, B/A e A/A. Só B/B deve mostrar `APPLIED_BEFORE_RELEASE` para a segunda cobrança da mesma loja. O [registro local](docs/concurrency/rollout.txt) contém 15 pagamentos e 90 reenvios no total. Os recibos da versão nova continuam válidos após a reversão.

### Confira os números ou rode uma nova comparação

Com Python 3.10+ e a biblioteca padrão, execute os comandos abaixo. No Windows, substitua `python3` por `python` se necessário.

```sh
python3 -B -m unittest discover -s scripts -p "test_*.py"
python3 -B scripts/check_benchmark.py docs/concurrency/results.json
python3 -B scripts/plot_benchmark.py docs/concurrency/results.json --check docs/concurrency/latency.svg
```

Espere **21 testes Python aprovados**, quatro resumos e a confirmação do gráfico. Para uma nova medição, use o clone completo e os pré-requisitos do ensaio com duas instâncias mais Python. O script compila duas versões fixas. Acrescente `-Python /caminho/do/python` se necessário.

```sh
pwsh -NoProfile -NonInteractive -File ./scripts/concurrency.ps1 -Benchmark
```

O ensaio pode levar alguns minutos. Procure 16 linhas `PASS | pair` e a pasta indicada por `Verified results`. Abra `results.json`, `summary.json` e `latency.svg`. Salve o que quiser manter antes de executar o próximo `mvn clean`. Os testes usam dados fictícios e banco descartável, sem credenciais de pagamento nem conta AWS.

## 3. Rode a demonstração manual

Use a mesma janela do PowerShell 7.4+ para os blocos abaixo. O perfil `demo` carrega duas cobranças fictícias. Reserve as portas locais 8085 e 55432. A demonstração de Pix pode ocupar a mesma porta de banco. Escolha uma senha exclusiva para a base local e mantenha-a nas próximas execuções porque o volume do Compose é persistente.

```powershell
$env:LAB_DB_PASSWORD = Read-Host 'Local PostgreSQL password' -MaskInput
$env:ALPHA_WEBHOOK_SECRET = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
$env:BETA_WEBHOOK_SECRET = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
$env:SPRING_DATASOURCE_URL = 'jdbc:postgresql://127.0.0.1:55432/tenant_lab'
$env:SPRING_DATASOURCE_USERNAME = 'tenant_lab'
$env:SPRING_DATASOURCE_PASSWORD = $env:LAB_DB_PASSWORD
docker compose up -d --wait
```

Defina `JAVA_HOME` para o JDK 21. Inicie o JAR do passo 2 e espere o servidor ficar disponível em `127.0.0.1:8085`.

```powershell
$java = if ($IsWindows) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { Join-Path $env:JAVA_HOME 'bin/java' }
$options = @{}
if ($IsWindows) { $options.WindowStyle = 'Hidden' }
$server = Start-Process -FilePath $java -ArgumentList '-jar', 'target/tenant-payment-webhook-lab-0.1.0-SNAPSHOT.jar', '--spring.profiles.active=demo' -PassThru @options
```

```powershell
./scripts/demo.ps1
```

Na primeira execução, espere `APPLIED → DUPLICATE_EVENT → APPLIED → ALREADY_PAID`. O segundo `APPLIED` pertence à outra loja. As execuções seguintes já encontram as duas cobranças pagas.

## 4. Encerre a demonstração manual

```powershell
if (!$server.HasExited) { Stop-Process -Id $server.Id }
docker compose stop
```

Feche a sessão para descartar as variáveis temporárias. O volume mantém os dados. Para recomeçar com um banco isolado, use o passo 2.

## Limites de segurança

O serviço de demonstração escuta em loopback, limita o corpo a 16 KiB e exige chaves distintas por loja. Erros de persistência retornam HTTP 500 genérico. O benefício é uma linha em SQL. Provedores externos precisam de proteção própria contra duplicidade. Em produção, avalie o contrato oficial de assinatura e validade do provedor, rotação de segredos, TLS, limites de requisições e separação de permissões entre aplicação e migrações.
