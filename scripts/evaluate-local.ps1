param(
    [string]$BaseUrl = "http://127.0.0.1:8081",
    [PSCredential]$Credential = (Get-Credential),
    [string]$OutputPath = (Join-Path $PWD ("evaluation-" + (Get-Date -Format "yyyyMMdd-HHmmss") + ".csv"))
)
$ErrorActionPreference = "Stop"
if ($BaseUrl -notmatch '^http://(localhost|127\.0\.0\.1):[0-9]{1,5}$') { throw "Local HTTP endpoint required" }
if (Test-Path -LiteralPath $OutputPath) { throw "Output file already exists" }
$s = Invoke-RestMethod "$BaseUrl/api/session" -SessionVariable session
$headers = @{$s.csrfHeader = $s.csrfToken}
Invoke-RestMethod "$BaseUrl/login" -Method Post -Headers $headers -WebSession $session -Body @{
    username=$Credential.UserName
    password=$Credential.GetNetworkCredential().Password
} | Out-Null
$s = Invoke-RestMethod "$BaseUrl/api/session" -WebSession $session
if (!$s.username) { throw "Login failed" }
$headers = @{$s.csrfHeader = $s.csrfToken}
$rows = foreach ($line in Get-Content (Join-Path $PSScriptRoot "../evaluation/cases.tsv") -Encoding utf8) {
    $q, $product, $section = $line.Split("`t")
    $body = [Text.Encoding]::UTF8.GetBytes((@{question=$q} | ConvertTo-Json -Compress))
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $hit = $false
    $wrong = 0
    try {
        $answer = Invoke-RestMethod "$BaseUrl/api/ask" -WebSession $session -Headers $headers -Method Post -ContentType "application/json;charset=utf-8" -Body $body -TimeoutSec 90
        $watch.Stop()
        $hit = @($answer.citations | Where-Object {$_.product -eq $product -and $_.title.EndsWith($section)}).Count -gt 0
        $wrong = @($answer.citations | Where-Object {$_.product -ne $product}).Count
        $kind = if ($answer.answer.StartsWith("本次生成格式异常。")) {"extract"} elseif ($answer.citations.Count) {"generated"} else {"no_citation"}
    } catch {
        $watch.Stop()
        $kind = "error"
        Write-Warning $_.Exception.Message
    }
    [pscustomobject]@{Question=$q; Product=$product; Section=$section; Hit=$hit; WrongProduct=$wrong; Kind=$kind; Milliseconds=$watch.ElapsedMilliseconds}
}
$rows | Export-Csv -LiteralPath $OutputPath -NoTypeInformation -Encoding utf8 -NoClobber
$rows | Group-Object Kind | Select-Object Name,Count
$times = @($rows.Milliseconds | Sort-Object)
"Hits {0}/{1}, p50 {2}ms, p95 {3}ms" -f @($rows.Where({$_.Hit})).Count, $rows.Count, $times[[Math]::Ceiling(.50*$times.Count)-1], $times[[Math]::Ceiling(.95*$times.Count)-1]
if ($rows.Where({!$_.Hit -or $_.WrongProduct -gt 0}).Count) {throw "Inspect the failed cases in $OutputPath"}
