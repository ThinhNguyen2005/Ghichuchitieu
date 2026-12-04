[CmdletBinding()]
param(
    [ValidateSet('Test', 'Check', 'Smoke', 'Rls')]
    [string]$Mode = 'Check',
    [ValidateSet('Auto', 'Full', 'Play', 'Both')]
    [string]$Flavor = 'Auto',
    [string]$TestFilter,
    [string]$DeviceId,
    [string]$PsqlPath = 'psql'
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$gradle = Join-Path $repo 'gradlew.bat'
$gradleFlags = @('--no-daemon', '--max-workers=1', '-Dkotlin.compiler.execution.strategy=in-process', '-Dorg.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m -XX:+UseG1GC -Dfile.encoding=UTF-8')

function Stop-WithError([string]$Message, [int]$ExitCode = 1) {
    [Console]::Error.WriteLine("[FAIL] $Message")
    exit $ExitCode
}

function Invoke-Gradle([string[]]$Tasks) {
    Write-Output "[RUN] .\gradlew.bat $($Tasks -join ' ')"
    Push-Location $repo
    $gradleExitCode = 1
    try {
        $oldSerial = $env:ANDROID_SERIAL
        if ($Mode -eq 'Smoke') { $env:ANDROID_SERIAL = $DeviceId }
        & $gradle @gradleFlags @Tasks
        $gradleExitCode = $LASTEXITCODE
    } finally {
        if ($Mode -eq 'Smoke') { $env:ANDROID_SERIAL = $oldSerial }
        Pop-Location
    }
    if ($gradleExitCode -ne 0) { Stop-WithError "Gradle exited with code $gradleExitCode. See app/build/reports and app/build/reports/detekt/ for task reports." $gradleExitCode }
}

if ($Mode -eq 'Rls') {
    $psql = Get-Command $PsqlPath -CommandType Application -ErrorAction SilentlyContinue
    if (-not $psql) { Stop-WithError "psql not found: $PsqlPath" }
    $sql = Join-Path $repo 'supabase\tests\rls_verification.sql'
    if (-not (Test-Path -LiteralPath $sql)) { Stop-WithError "RLS verification SQL not found: $sql" }
    Write-Output "[RUN] Local RLS SQL: $sql (127.0.0.1:54322)"
    & $psql.Source 'host=127.0.0.1 hostaddr=127.0.0.1 port=54322 user=postgres dbname=postgres connect_timeout=5' -X -w -v ON_ERROR_STOP=1 -f $sql
    $psqlExitCode = $LASTEXITCODE
    if ($psqlExitCode -ne 0) { Stop-WithError "Local psql check failed with code $psqlExitCode." $psqlExitCode }
    Write-Output '[OK] Local SQL completed.'
    exit 0
}

$configPath = Join-Path $repo 'app\google-services.json'
$hasConfig = Test-Path -LiteralPath $configPath
$configured = @()
if ($hasConfig) {
    try { $googleConfig = Get-Content -LiteralPath $configPath -Raw | ConvertFrom-Json }
    catch { Stop-WithError 'app/google-services.json is malformed; check the local Firebase configuration.' }
    $packages = @($googleConfig.client | ForEach-Object { $_.client_info.android_client_info.package_name })
    if ('com.notepay.full.debug' -in $packages) { $configured += 'Full' }
    if ('com.notepay.debug' -in $packages) { $configured += 'Play' }
    if ($configured.Count -eq 0) { Stop-WithError 'app/google-services.json has no client matching a debug flavor package.' }
} else { $configured = @('Full', 'Play') }
if ($Flavor -eq 'Auto') {
    $flavors = @($configured)
    foreach ($candidate in @('Full', 'Play')) {
        if ($candidate -notin $flavors) { Write-Output "[SKIP] $candidate flavor: matching google-services client is not configured." }
    }
} elseif ($Flavor -eq 'Both') {
    $flavors = @('Full', 'Play')
} else {
    $flavors = @($Flavor)
}
if ($Flavor -ne 'Auto') {
    foreach ($candidate in $flavors) {
        if ($candidate -notin $configured) { Stop-WithError "$candidate flavor explicitly selected, but app/google-services.json has no matching package client." }
    }
}

if ($Mode -eq 'Smoke') {
    if (-not $DeviceId) { Stop-WithError 'Smoke mode requires an explicit -DeviceId.' }
    $sdk = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } elseif ($env:ANDROID_HOME) { $env:ANDROID_HOME } else {
        $sdkProperty = Get-Content (Join-Path $repo 'local.properties') -ErrorAction SilentlyContinue | Where-Object { $_ -match '^sdk\.dir=' } | Select-Object -First 1
        if ($sdkProperty) { ($sdkProperty -replace '^sdk\.dir=', '').Replace('\:', ':').Replace('\\', '\') } else { '' }
    }
    if (-not $sdk) { Stop-WithError 'Set ANDROID_HOME/ANDROID_SDK_ROOT or sdk.dir in local.properties before Smoke mode.' }
    if (-not (Test-Path -LiteralPath $sdk -PathType Container)) { Stop-WithError "Android SDK directory does not exist: $sdk" }
    $adb = Get-Command adb -CommandType Application -ErrorAction SilentlyContinue
    if (-not $adb -and (Test-Path (Join-Path $sdk 'platform-tools\adb.exe'))) { $adb = Get-Item (Join-Path $sdk 'platform-tools\adb.exe') }
    if (-not $adb) { Stop-WithError 'adb was not found on PATH.' }
    $adbPath = if ($adb -is [System.IO.FileInfo]) { $adb.FullName } else { $adb.Source }
    $deviceState = (& $adbPath -s $DeviceId get-state | Out-String).Trim()
    if ($LASTEXITCODE -ne 0 -or $deviceState -ne 'device') { Stop-WithError "ADB device is not ready: $DeviceId (state: $deviceState)" }
    Write-Output "[INFO] ADB device ready: $DeviceId"
}
if (-not (Test-Path -LiteralPath $gradle)) { Stop-WithError "Gradle wrapper not found: $gradle" }

$tasks = [System.Collections.Generic.List[string]]::new()
if ($Mode -eq 'Check') { $tasks.Add('detekt') }
foreach ($flavor in $flavors) {
    switch ($Mode) {
        'Test' {
            $tasks.Add(":app:test${flavor}DebugUnitTest")
            if ($TestFilter) { $tasks.Add('--tests'); $tasks.Add($TestFilter) }
        }
        'Check' {
            $tasks.Add(":app:lint${flavor}Debug")
            $tasks.Add(":app:test${flavor}DebugUnitTest")
            $tasks.Add(":app:compile${flavor}DebugAndroidTestKotlin")
            $tasks.Add(":app:assemble${flavor}Debug")
        }
        'Smoke' { $tasks.Add(":app:connected${flavor}DebugAndroidTest") }
    }
}
if ($Mode -eq 'Smoke') { Write-Output "[INFO] Smoke device: $DeviceId. No global device settings will be changed." }
Write-Output "[INFO] Mode=$Mode flavors=$($flavors -join ',')"
if ($Mode -eq 'Smoke') { Write-Output "[INFO] Instrumentation reports: app/build/reports/androidTests/connected/" }
if ($Mode -eq 'Test') { Write-Output '[INFO] Unit test reports: app/build/reports/tests/test*DebugUnitTest/' }
if ($Mode -eq 'Check') { Write-Output '[INFO] Reports: app/build/reports/lint-results-*.html; app/build/reports/tests/; app/build/reports/detekt/' }
Invoke-Gradle -Tasks $tasks.ToArray()
Write-Output '[OK] Requested verification completed.'
