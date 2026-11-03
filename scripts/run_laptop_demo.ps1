param(
    [switch]$SkipBuild,
    [switch]$NoBrowser,
    [int]$Port = 8765,
    [string]$ModelRoot,
    [string]$Database
)
$ErrorActionPreference = 'Stop'
$taskRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$demoLogRoot = Join-Path $taskRoot 'build/laptop-live'
New-Item -ItemType Directory -Force -Path $demoLogRoot | Out-Null
$serverProcess = $null
$url = "http://127.0.0.1:$Port"
$oldPython = $env:HJP_PYTHON
$oldModel = $env:HJP_GEMMA_MODEL
$oldEmbed = $env:HJP_EMBED_MODEL_DIR
$oldDb = $env:HJP_DESKTOP_DB
try {
    [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
    $env:PYTHONIOENCODING = 'utf-8'
    if (-not $ModelRoot) { $ModelRoot = $env:HJP_MODEL_DIR }
    if (-not $ModelRoot) { $ModelRoot = Join-Path (Split-Path $taskRoot -Parent) 'HJP_limitededition-main/models' }
    if (-not (Test-Path -LiteralPath $ModelRoot -PathType Container)) {
        throw "Required model folder is missing: $ModelRoot. Set HJP_MODEL_DIR or use -ModelRoot with the prepared model directory."
    }
    $ModelRoot = (Resolve-Path -LiteralPath $ModelRoot).Path
    if (-not $Database) { $Database = Join-Path $taskRoot 'build/hjp-live-demo.db' }
    $Database = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Database)
    $pythonExe = $env:HJP_PYTHON
    if (-not $pythonExe -and (Test-Path -LiteralPath 'C:/Python314/python.exe')) { $pythonExe = 'C:/Python314/python.exe' }
    if (-not $pythonExe) { $pythonExe = (Get-Command python -ErrorAction Stop).Source }
    $env:HJP_PYTHON = $pythonExe
    $env:HJP_GEMMA_MODEL = Join-Path $ModelRoot 'gemma-4-E2B-it.litertlm'
    $env:HJP_EMBED_MODEL_DIR = Join-Path $ModelRoot 'embeddinggemma-300m-onnx'
    $env:HJP_DESKTOP_DB = $Database

    # Never attach to an unknown server, silently switch ports, or overwrite live JARs.
    $portProbe = New-Object System.Net.Sockets.TcpClient
    try {
        $connect = $portProbe.ConnectAsync('127.0.0.1', $Port)
        if ($connect.Wait(300) -and $portProbe.Connected) { throw "Port $Port is already occupied. Stop that server first, or choose -Port." }
    } catch [System.AggregateException] {
        # Connection refused means the port is available.
    } finally { $portProbe.Dispose() }

    Write-Host 'HJP laptop live demo: checking required models and runtime...'
    & $pythonExe -X utf8 (Join-Path $PSScriptRoot 'check_laptop_setup.py') --repo $taskRoot --models $ModelRoot --db $Database --report (Join-Path $demoLogRoot 'setup.json')
    if ($LASTEXITCODE -ne 0) { throw 'Required setup failed. No fallback was used.' }
    $runner = Join-Path $PSScriptRoot 'run_desktop_web.ps1'
    $runnerArguments = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', ('"' + $runner + '"'), '-Browser', '-Port', "$Port")
    if ($SkipBuild) { $runnerArguments += '-SkipBuild' }
    $stdoutLog = Join-Path $demoLogRoot 'server-out.log'
    $stderrLog = Join-Path $demoLogRoot 'server-error.log'
    $serverProcess = Start-Process -FilePath 'powershell.exe' -ArgumentList $runnerArguments -WorkingDirectory $taskRoot -WindowStyle Hidden -PassThru -RedirectStandardOutput $stdoutLog -RedirectStandardError $stderrLog
    $serverProcess.Id | Set-Content -LiteralPath (Join-Path $demoLogRoot 'launcher-child.pid') -Encoding ASCII
    Write-Host 'Loading actual OCR/KIE, EmbeddingGemma and Gemma. The first startup may take several minutes.'
    $deadline = [DateTime]::UtcNow.AddMinutes(20)
    $status = $null
    while ([DateTime]::UtcNow -lt $deadline) {
        $serverProcess.Refresh()
        if ($serverProcess.HasExited) {
            Get-Content -LiteralPath $stderrLog -Tail 15 -ErrorAction SilentlyContinue | Write-Host
            throw "Server exited ($($serverProcess.ExitCode)). See $demoLogRoot."
        }
        try {
            $status = Invoke-RestMethod -Uri "$url/api/status" -TimeoutSec 2
        } catch [System.Net.WebException] {
            if ($_.Exception.Response) { throw 'Server returned an error during startup. Check the server log.' }
        }
        if ($status) { break }
        Start-Sleep -Seconds 2
    }
    if (-not $status) { throw 'Startup timed out; no model failure was skipped. Check the logs.' }
    if ($status.model.identifiedBy -ne 'KNOWN_ARTIFACT_VERIFIED' -or -not $status.browserMode) {
        throw 'The endpoint is not the verified actual-model browser server.'
    }
    if ([System.IO.Path]::GetFullPath([string]$status.db) -ine $Database -or
        [System.IO.Path]::GetFullPath([string]$status.model.path) -ine [System.IO.Path]::GetFullPath($env:HJP_GEMMA_MODEL)) {
        throw 'The endpoint is using a different database or model. Stop that server first.'
    }
    Write-Host "Ready: $url"
    Write-Host "Database: $Database ($($status.cards) cards)"
    Write-Host 'Email/SMS/calendar open editable drafts; final sending/import requires your action.'
    if (-not $NoBrowser) { Start-Process $url }
    Read-Host 'Keep this window open during the demo. Press ENTER to stop' | Out-Null
} finally {
    if ($serverProcess) {
        $serverProcess.Refresh()
        if (-not $serverProcess.HasExited) {
            # Only the process created above and its descendants, never other Java/Python work.
            & taskkill.exe /PID $serverProcess.Id /T /F *> $null
        }
    }
    $env:HJP_PYTHON = $oldPython
    $env:HJP_GEMMA_MODEL = $oldModel
    $env:HJP_EMBED_MODEL_DIR = $oldEmbed
    $env:HJP_DESKTOP_DB = $oldDb
}
