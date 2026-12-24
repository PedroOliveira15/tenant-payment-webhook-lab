#Requires -Version 7.2
param(
    [uri]$BaseUrl = 'http://127.0.0.1:8085',
    [hashtable]$Secrets = @{ alpha = $env:ALPHA_WEBHOOK_SECRET; beta = $env:BETA_WEBHOOK_SECRET }
)

$ErrorActionPreference = 'Stop'
if (!$BaseUrl.IsLoopback -or $BaseUrl.Scheme -ne 'http' -or $BaseUrl.UserInfo -or
    $BaseUrl.AbsolutePath -ne '/' -or $BaseUrl.Query -or $BaseUrl.Fragment) {
    throw 'Use a local HTTP origin for the demo.'
}
$origin = $BaseUrl.GetLeftPart([UriPartial]::Authority)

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
    $response = Invoke-RestMethod -Method Post -Uri "$origin/api/tenants/$Tenant/payment-events" `
        -ContentType 'application/json' -Headers @{'X-Demo-Signature' = $signature} -Body $payload `
        -NoProxy -MaximumRedirection 0 -TimeoutSec 10
    [pscustomobject]@{ Tenant = $Tenant; Event = $EventId; Outcome = $response.outcome }
}

$event = [Guid]::NewGuid().ToString('N')
Send-Confirmation 'alpha' $event 5000 $Secrets.alpha
Send-Confirmation 'alpha' $event 5000 $Secrets.alpha
Send-Confirmation 'beta' $event 7900 $Secrets.beta
Send-Confirmation 'alpha' "$event-second" 5000 $Secrets.alpha
