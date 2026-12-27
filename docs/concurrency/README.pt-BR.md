# A ativação lenta de um benefício atrasa as outras compras?

[English](README.md) · **Português (Brasil)** · [Início do projeto](../../README.pt-BR.md) · [Decisão de arquitetura em inglês](../adr/0001-payment-concurrency.md)

**Sim, quando o serviço bloqueava a loja inteira.** Pausei a gravação de um benefício no PostgreSQL. Na versão antiga (A), outra cobrança da mesma loja esperou pela primeira transação. Com duas instâncias da versão nova (B), a segunda compra foi confirmada enquanto a primeira ainda estava pausada. [Reverter uma das instâncias](#atualização-e-reversão-com-uma-transação-em-aberto) trouxe a espera de volta sem duplicar a ativação.

Depois, acrescentei 60 ms a cada uma de 64 ativações na loja Alpha. Nos **outros 448 pedidos da Alpha**, a mediana do p95 foi de **161,7 ms em A e 23,2 ms em B**. A repetição mediu **310,7 ms e 54,6 ms**. B teve o menor p95 em 8 dos oito pares com atraso. As **24.576 requisições medidas** nas duas séries foram conciliadas com os recibos, pagamentos e benefícios no PostgreSQL. Os [controles variaram bastante](#limites), por isso o tamanho do ganho depende do ambiente.

![Tempo de resposta dos mesmos 448 pedidos da Alpha em quatro pares. Com atraso, a mediana do p95 foi de 161,7 para 23,2 ms. No controle, foi de 66,0 para 19,8 ms.](latency.svg)

## Resultados em uma máquina de desenvolvimento

Cada rodada enviou 768 webhooks assinados a dois processos Java. A primeira tabela de cada série mostra **p95 / p99 em milissegundos** dos 448 pedidos fora da lista de atrasos, dos 512 pedidos da Alpha e dos 256 pedidos da Beta. A taxa em req/s abrange as duas lojas. A última coluna indica a porcentagem de amostras do banco com espera por bloqueio na consulta da loja. A segunda tabela traz o **p95 daqueles mesmos 448 pedidos** em cada par. As colunas mostram A → B mesmo quando B rodou primeiro.

### Primeira série

[Requisições e amostras de bloqueio](results.json) · [Resumo das 16 rodadas](summary.json) · [Gráfico](latency.svg)

| Cenário | Versão | Alpha 448 | Alpha 512 | Beta 256 | req/s | Espera na loja |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Atraso | A | **161,7 / 175,0** | 162,8 / 175,7 | 29,6 / 39,0 | 119,4 | 99,4% |
| Atraso | B | **23,2 / 29,0** | 71,4 / 79,7 | 23,4 / 29,4 | 634,1 | 0,0% |
| Controle | A | **66,0 / 105,6** | 67,6 / 104,8 | 44,3 / 64,3 | 272,6 | 98,9% |
| Controle | B | **19,8 / 27,1** | 19,8 / 25,3 | 19,3 / 27,6 | 1007,4 | 0,0% |

| Par | Ordem | Atraso, A → B (ms) | Controle, A → B (ms) |
| --- | --- | ---: | ---: |
| 1 | A, B | 356,5 → 40,8 | 356,6 → 29,6 |
| 2 | B, A | 155,8 → 33,2 | 40,0 → 27,0 |
| 3 | A, B | 155,9 → 13,3 | 49,8 → 12,7 |
| 4 | B, A | 167,6 → 9,7 | 82,1 → 12,6 |

### Repetição com outro banco e novas JVMs

[Requisições e amostras de bloqueio](repeat-results.json) · [Resumo das 16 rodadas](repeat-summary.json) · [Gráfico](repeat-latency.svg)

| Cenário | Versão | Alpha 448 | Alpha 512 | Beta 256 | req/s | Espera na loja |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Atraso | A | **310,7 / 820,5** | 320,6 / 824,2 | 112,6 / 156,0 | 53,1 | 99,5% |
| Atraso | B | **54,6 / 73,4** | 90,7 / 108,0 | 56,0 / 70,8 | 331,5 | 0,0% |
| Controle | A | **794,8 / 1053,1** | 796,1 / 1052,5 | 185,2 / 419,1 | 58,2 | 99,5% |
| Controle | B | **56,0 / 72,1** | 55,9 / 72,9 | 55,9 / 72,4 | 367,5 | 0,0% |

| Par | Ordem | Atraso, A → B (ms) | Controle, A → B (ms) |
| --- | --- | ---: | ---: |
| 1 | A, B | 320,5 → 45,3 | 1370,3 → 68,6 |
| 2 | B, A | 959,2 → 38,1 | 1528,8 → 57,1 |
| 3 | A, B | 300,9 → 66,5 | 219,3 → 55,0 |
| 4 | B, A | 228,7 → 63,8 | 219,4 → 42,4 |

## Por que a segunda compra esperava

Na [versão inicial](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/commit/c910e7483ee5225b98e6c6f2b2f36b8430e8ed79), a transação mantinha um bloqueio exclusivo na linha da loja até gravar o benefício. [A mudança](https://github.com/PedroOliveira15/tenant-payment-webhook-lab/compare/c910e7483ee5225b98e6c6f2b2f36b8430e8ed79...7d81d40cb533a04c43a07f8cd0951331eea7c5f1) permite que instâncias atualizadas compartilhem a proteção da loja. Cada transação bloqueia a cobrança que altera. A chave única por loja e evento decide a disputa quando o mesmo evento identifica duas compras. O [ADR 0001](../adr/0001-payment-concurrency.md) detalha a nova leitura após um conflito e a compatibilidade com a versão antiga.

### Atualização e reversão com uma transação em aberto

O [teste de compatibilidade](../../src/test/java/br/dev/pedro/lab/Compatibility.java) mantém um bloqueio consultivo no PostgreSQL. Quando a instância 0 chega à inserção do benefício, um gatilho exclusivo do teste a faz esperar. O teste identifica quem bloqueou a operação com `pg_blocking_pids`, envia outra cobrança para a instância 1 e consulta o estado confirmado no banco antes de soltar a primeira transação. Assim conseguimos verificar a ordem de conclusão sem estipular um limite de latência para a melhoria.

| Instância 0 / 1 | Segunda compra da mesma loja | Outra loja | Reenvios verificados |
| --- | --- | --- | ---: |
| A / A | Esperou em `FOR UPDATE` | Concluiu antes da liberação | 6 |
| A / B | Esperou em `FOR KEY SHARE` | Concluiu antes da liberação | 12 |
| B / B | **Concluiu antes da liberação** | Concluiu antes da liberação | 18 |
| B / A | Esperou em `FOR UPDATE` | Concluiu antes da liberação | 24 |
| A / A | Esperou em `FOR UPDATE` | Concluiu antes da liberação | 30 |

[Registro da execução](rollout.txt) · [Cenários JUnit](../../src/test/java/br/dev/pedro/tenantpayments/WebhookIntegrationTest.java)

As cinco etapas compartilharam um banco descartável. Cada etapa acrescentou três pagamentos e reenviou todos os eventos acumulados às duas instâncias. Os 90 reenvios retornaram `DUPLICATE_EVENT`. Ao final, cada um dos 15 pagamentos tinha um recibo correspondente e um benefício, incluindo os gravados por B. Nessa execução B foi o commit `3e1b436`, com o mesmo código de aplicação do B do benchmark. O CI repete o ensaio de compatibilidade com a revisão em análise.

## Como reproduzir a comparação

Faça um [clone completo](../../README.pt-BR.md#1-baixe-o-projeto) e siga os [pré-requisitos locais](../../README.pt-BR.md#duas-instâncias-e-reversão). Execute os comandos na raiz do projeto. O segundo requer também Python 3.10+. Repita-o para obter outra série.

```sh
pwsh -NoProfile -NonInteractive -File ./scripts/concurrency.ps1
pwsh -NoProfile -NonInteractive -File ./scripts/concurrency.ps1 -Benchmark
```

O [script](../../scripts/concurrency.ps1) exibe o caminho criado em `target/`. Cada execução preserva as séries publicadas. O [CI](../../.github/workflows/ci.yml) verifica os dois conjuntos de evidências e faz uma nova comparação. O critério de aprovação é a integridade da medição e dos dados. O tempo pode variar.

1. **Versões fixas.** O script compila `pom.xml` e `src/main` dos commits `c910e74` (A) e `7d81d40` (B). O [código de medição](../../src/test/java/br/dev/pedro/lab/Experiment.java) fica fora do JAR executável. As séries locais usaram Windows, JDK 21.0.2, Maven 3.9.11 e [PostgreSQL 17.12](../../src/test/resources/postgres-image.txt) em Docker com dados temporários em memória. Cada JVM roda em loopback com `ActiveProcessorCount=2`, heap de 128 a 256 MiB e até oito conexões no pool.
2. **Ordem de execução.** Os quatro pares alternam A/B, B/A, A/B e B/A. Cada versão em cada par inicia dois processos novos e faz dois aquecimentos sem atraso. Nos pares 1 e 4 o controle vem primeiro. Nos pares 2 e 3 o atraso vem primeiro. Os dados das cobranças são recriados a cada rodada. Uma série usa um banco, 16 rodadas medidas e 16 aquecimentos excluídos, todos com 768 requisições.
3. **Carga definida antes da medição.** O [cliente](../../src/test/java/br/dev/pedro/lab/Workload.java) prepara e assina os webhooks. Oito fluxos sequenciais atendem à loja Alpha e quatro à Beta. Cada fluxo envia 64 pedidos distintos, aguardando a resposta anterior. Fluxos pares e ímpares usam instâncias diferentes. As lojas reutilizam parte dos mesmos IDs numéricos.
4. **Atraso controlado.** Um [gatilho exclusivo do ensaio](../../src/test/java/br/dev/pedro/lab/BenchmarkData.java) consulta a lista de atrasos antes de inserir benefícios da Alpha. Nas rodadas com atraso, chama `pg_sleep(0.060)` para 64 IDs, alternando o fluxo a cada passo. O SQL verifica uma chamada por ID selecionado. No controle a lista está vazia. O grupo `alphaFast` usa os mesmos 448 IDs **não selecionados** nos dois cenários, inclusive suas respostas mais lentas. A Beta nunca recebe atraso artificial.
5. **Conciliação.** Cada pedido medido deve retornar HTTP 200 e `APPLIED`. Uma consulta SQL verifica por chave o recibo esperado, o pagamento com baixa e a única ativação. Faltas, duplicações e efeitos extras invalidam a rodada. A medição usa pedidos distintos. Os testes de integração cobrem duplicatas, conflitos e falha de quem assumiu o evento primeiro.

### Como ler os dados brutos

Cada entrada de `rows` contém `[loja, cobrança, instância, inícioUs, fimUs, HTTP, resultado, reciboCorreto, pago, ativado]`. O código 0 indica Alpha e 1 indica Beta. Os três últimos campos registram verificações contra o SQL. O [validador offline](../../scripts/check_benchmark.py) confere esses registros. Para verificar o banco em execução, repita o ensaio.

O cliente mede o intervalo entre o envio e a leitura da resposta com relógio monotônico. Inclui o HTTP local e o escalonamento. A assinatura, o preparo da base e a conciliação ficam de fora. A taxa divide 768 pelo tempo em segundos entre a largada comum e a última resposta. Os percentis de cada rodada usam o método do posto mais próximo. Cada célula das tabelas resume quatro rodadas pela mediana de seus resultados, separando versão e cenário.

O campo `samples` registra `[tempoUs, conexõesAguardandoBloqueio, aguardandoNaConsultaDaLoja]`. O observador consulta `pg_stat_activity` nas duas instâncias antes, durante e depois da carga, com cerca de 10 ms de espera entre consultas. A última coluna conta conexões ativas esperando por bloqueio em consultas iniciadas por `SELECT id FROM tenant`. O percentual indica quantas amostras tiveram ao menos uma dessas esperas, considerando as duas lojas. Esperas breves podem passar despercebidas. O ensaio de compatibilidade identifica diretamente o bloqueador.

## Limites

O efeito variou. Para os 448 pedidos fora da lista de atrasos, os intervalos do p95 na primeira série com atraso foram **155,8–356,5 ms em A** e **9,7–40,8 ms em B**. Na repetição, os intervalos foram **228,7–959,2 ms (A)** e **38,1–66,5 ms (B)**. Mantive todas as rodadas, inclusive uma inversão importante na repetição. Na versão antiga, o **controle foi mais lento que o cenário com atraso** (794,8 contra 310,7 ms). Na Beta, que não recebeu atraso artificial, o p95 em A variou no intervalo de 72,0–585,0 ms nessa série com atraso. Os números não isolam o efeito dos 60 ms nem permitem prometer um ganho fixo. A evidência direta de que outro pedido pode avançar é a ordem de conclusão observada com a primeira transação pausada.

A carga diminui quando uma resposta demora. O ensaio não estima capacidade de produção nem latência sob taxa de chegada fixa. As JVMs, o gerador e o banco usaram a mesma máquina de desenvolvimento. O armazenamento temporário não reproduz a durabilidade de disco em produção. O benefício é uma linha em SQL. Um efeito em outro serviço exigiria garantias próprias. Todo o tráfego foi sintético, sem conta AWS, credenciais de um intermediador ou dinheiro real.
