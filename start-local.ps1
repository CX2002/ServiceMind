$ErrorActionPreference = 'Stop'

function Invoke-Compose {
    & docker compose @args
    if ($LASTEXITCODE -ne 0) {
        throw "Docker Compose failed (exit $LASTEXITCODE)."
    }
}

$ollama = (Get-Command ollama -CommandType Application -ErrorAction Stop).Source
$stateDirectory = Join-Path $PSScriptRoot 'data/ollama-local'
$stateFile = Join-Path $stateDirectory 'process.json'
$stdout = Join-Path $stateDirectory 'stdout.log'
$stderr = Join-Path $stateDirectory 'stderr.log'
$port = 11435
$localUrl = "http://127.0.0.1:$port"

function Get-LocalOllamaListener {
    Get-NetTCPConnection -LocalAddress 127.0.0.1 -LocalPort $port -State Listen -ErrorAction SilentlyContinue
}

function Test-LocalOllama {
    try {
        $version = Invoke-RestMethod "$localUrl/api/version" -TimeoutSec 2
        return [bool]$version.version
    } catch {
        return $false
    }
}

function Get-ProcessStamp($process) {
    $process.StartTime.ToUniversalTime().Ticks.ToString()
}

New-Item -ItemType Directory -Path $stateDirectory -Force | Out-Null
$listener = Get-LocalOllamaListener
if ($listener) {
    $existing = Get-Process -Id $listener.OwningProcess
    if (!(Test-Path -LiteralPath $stateFile)) {
        throw "Port $port is already in use by another process."
    }
    $state = Get-Content -Raw -LiteralPath $stateFile | ConvertFrom-Json
    if ($state.pid -ne $existing.Id -or $state.started -ne (Get-ProcessStamp $existing)) {
        throw "Port $port is already in use by another process."
    }
} else {
    $previousHost = $env:OLLAMA_HOST
    $previousCloud = $env:OLLAMA_NO_CLOUD
    $previousPrune = $env:OLLAMA_NOPRUNE
    try {
        $env:OLLAMA_HOST = "127.0.0.1:$port"
        $env:OLLAMA_NO_CLOUD = '1'
        $env:OLLAMA_NOPRUNE = '1'
        $existing = Start-Process -FilePath $ollama -ArgumentList 'serve' -WindowStyle Hidden -PassThru `
            -RedirectStandardOutput $stdout -RedirectStandardError $stderr
        @{ pid = $existing.Id; started = (Get-ProcessStamp $existing) } |
            ConvertTo-Json -Compress | Set-Content -LiteralPath $stateFile -Encoding utf8
    } finally {
        $env:OLLAMA_HOST = $previousHost
        $env:OLLAMA_NO_CLOUD = $previousCloud
        $env:OLLAMA_NOPRUNE = $previousPrune
    }

    for ($attempt = 0; $attempt -lt 30 -and !(Test-LocalOllama); $attempt++) {
        if ($existing.HasExited) { break }
        Start-Sleep -Milliseconds 500
    }
}

$listener = Get-LocalOllamaListener
if (!$listener -or $listener.OwningProcess -ne $existing.Id -or !(Test-LocalOllama) -or
    !(Select-String -LiteralPath $stdout, $stderr -SimpleMatch 'Ollama cloud disabled: true' -Quiet -ErrorAction SilentlyContinue)) {
    throw "Local-only Ollama did not start on port $port. Check $stderr."
}

$chatModel = if ($env:RAG_CHAT_MODEL) { $env:RAG_CHAT_MODEL } else { 'qwen2.5:3b' }
$embeddingModel = if ($env:RAG_EMBEDDING_MODEL) { $env:RAG_EMBEDDING_MODEL } else { 'qwen3-embedding:0.6b' }
foreach ($model in @($chatModel, $embeddingModel)) {
    try {
        $payload = @{ model = $model } | ConvertTo-Json -Compress
        Invoke-RestMethod "$localUrl/api/show" -Method Post -ContentType 'application/json' -Body $payload -TimeoutSec 15 | Out-Null
    } catch {
        throw "Local Ollama model $model is unavailable. Download it with 'ollama pull $model', then rerun this script."
    }
}

Push-Location $PSScriptRoot
try {
    Invoke-Compose run --rm -T model-prepare-reranker
    Invoke-Compose --profile app up -d --build --wait --wait-timeout 420
} finally {
    Pop-Location
}
$webPort = if ($env:RAG_PORT) { $env:RAG_PORT } else { '8081' }
Write-Output "Aftercare workspace: http://127.0.0.1:$webPort/"
