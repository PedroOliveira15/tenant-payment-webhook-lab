param([string]$BaseUrl = 'http://127.0.0.1:8085')

$ErrorActionPreference = 'Stop'

function Send-Confirmation([string]$Tenant, [string]$EventId, [int]$Amount, [string]$Secret) {
    if ([string]::IsNullOrWhiteSpace($Secret)) {
        throw "Defina a chave do tenant $Tenant no ambiente deste PowerShell."
    }
    $json = [ordered]@{
        eventId = $EventId
        paymentId = 'pay-demo'
        type = 'payment.confirmed'
        amountCents = $Amount
        currency = 'BRL'
    } | ConvertTo-Json -Compress
    $payload = [Text.Encoding]::UTF8.GetBytes($json)
    $mac = [Security.Cryptography.HMACSHA256]::new([Text.Encoding]::UTF8.GetBytes($Secret))
    try {
        $signature = [BitConverter]::ToString($mac.ComputeHash($payload)).Replace('-', '').ToLowerInvariant()
    } finally {
        $mac.Dispose()
    }
    $response = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/tenants/$Tenant/payment-events" `
        -ContentType 'application/json' -Headers @{'X-Demo-Signature' = $signature} -Body $payload
    [pscustomobject]@{ Tenant = $Tenant; Event = $EventId; Outcome = $response.outcome }
}

$event = [Guid]::NewGuid().ToString('N')
Send-Confirmation 'alpha' $event 5000 $env:ALPHA_WEBHOOK_SECRET
Send-Confirmation 'alpha' $event 5000 $env:ALPHA_WEBHOOK_SECRET
Send-Confirmation 'beta' $event 7900 $env:BETA_WEBHOOK_SECRET
Send-Confirmation 'alpha' "$event-second" 5000 $env:ALPHA_WEBHOOK_SECRET
