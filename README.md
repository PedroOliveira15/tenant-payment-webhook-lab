# Tenant Payment Webhook Lab

Um protótipo de backend em Java 21 e Spring Boot para SaaS B2B2C. Uma confirmação de pagamento libera um benefício para a empresa correta. Reenvios, confirmações adicionais para a mesma cobrança e identificadores iguais em empresas diferentes não duplicam nem misturam as ativações.

## Rodar localmente

Requisitos: JDK 21 e Maven. O servidor escuta apenas em `127.0.0.1:8085` e usa H2 persistido no diretório `data/`.

No PowerShell, gere duas chaves locais e inicie o servidor:

```powershell
$env:ALPHA_WEBHOOK_SECRET = [Guid]::NewGuid().ToString('N')
$env:BETA_WEBHOOK_SECRET = [Guid]::NewGuid().ToString('N')
mvn spring-boot:run
```

Use os mesmos valores no PowerShell que executar `./scripts/demo.ps1`. Uma opção é empacotar e iniciar a aplicação com `Start-Process` no mesmo console, de modo que a aplicação herde as duas variáveis. O script lê as chaves do ambiente e imprime apenas os resultados:

```powershell
mvn clean package
Start-Process -FilePath java -ArgumentList '-jar', 'target/tenant-payment-webhook-lab-0.1.0-SNAPSHOT.jar'
# Depois que o servidor estiver pronto:
./scripts/demo.ps1
```

Em um banco novo, os resultados esperados são:

| Evento | Empresa | Resultado |
| --- | --- | --- |
| Primeira confirmação | alpha | `APPLIED` |
| Reenvio do mesmo evento | alpha | `DUPLICATE_EVENT` |
| Mesmo identificador de evento em outra empresa | beta | `APPLIED` |
| Evento distinto para uma cobrança já baixada | alpha | `ALREADY_PAID` |

O script cria novos identificadores a cada execução. Como os dois pagamentos persistem, a primeira confirmação de cada empresa passa a retornar `ALREADY_PAID` em execuções posteriores.

## Como funciona

```mermaid
flowchart LR
    A[Evento sintético assinado] --> B[Verificar assinatura da empresa]
    B --> C[Conferir cobrança, moeda e valor]
    C --> D[Registrar recibo e aplicar pagamento na mesma transação]
    D --> E[Liberar benefício uma única vez]
```

- Cada empresa tem uma chave HMAC própria. A assinatura cobre o corpo HTTP original. As fixtures publicadas são sintéticas e as chaves do servidor vêm do ambiente.
- `payment`, `receipt` e `benefit_access` usam chaves compostas com `tenant_id`. Um bloqueio transacional na linha da empresa serializa confirmações concorrentes daquela empresa. A baixa, o recibo e a ativação são persistidos na mesma transação.
- O contrato `X-Demo-Signature` é específico deste laboratório. A demo usa eventos sintéticos, armazenamento local e dados de duas empresas fictícias. Uma integração em produção exigiria o contrato do gateway, gestão de segredos, limites de tráfego e observabilidade.

## Evidência

`mvn test` executa cinco testes com HTTP real e H2 isolado. A suíte cobre duplicação sequencial e concorrente, rejeição da chave de outra empresa, IDs compartilhados entre empresas, cobrança desconhecida e divergência de valor.

A confirmação real de um Pix no sandbox oficial do Mercado Pago está documentada no [estudo de caso da demo Pix](https://github.com/PedroOliveira15/pix-webhook-demo/blob/main/docs/case-study-en.md).
