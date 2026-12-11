# Runs on the Windows host (sent by lane-windows.ps over ssh -> WSL -> powershell.exe): one leg of review.yaml's
# build-windows job, in folders of our own under <Root> (default %USERPROFILE%\ditchoom-gate). Nothing outside
# <Root> is written; the JDKs are user-level zips; no PATH, registry or system setting is touched.
#
#   win-run.ps1 -Sha <sha> -Leg plain|jdk21|jfr [-Workers N] [-Tasks quick|full]
# Expects, from the lane script:  <Root>\in\src.tgz  (git archive of the commit)  and
#   <Root>\in\natives\quiche_jni.dll + <Root>\in\natives\win-rwlock-selftest\{wrapped,control}.exe
param(
  [Parameter(Mandatory = $true)][string]$Sha,
  [string]$Leg = 'plain',
  [int]$Workers = 8,
  [string]$Tasks = 'full',
  [string]$ExtraArgs = '',
  [switch]$SkipRwlockSelftest,
  [string]$Root = (Join-Path $env:USERPROFILE 'ditchoom-gate')
)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

function Ensure-Jdk([string]$Major) {
  $dir = Join-Path $Root "jdk\$Major"
  if (Test-Path (Join-Path $dir 'bin\java.exe')) { return $dir }
  New-Item -ItemType Directory -Force -Path (Join-Path $Root 'jdk') | Out-Null
  # Zulu, as CI's setup-jdk (zulu is the primary distribution; do not switch it).
  $api = "https://api.azul.com/metadata/v1/zulu/packages/?java_version=$Major&os=windows&arch=x64&archive_type=zip&java_package_type=jdk&javafx_bundled=false&latest=true&release_status=ga&availability_types=CA&page=1&page_size=10"
  $pkg = (Invoke-RestMethod -Uri $api) | Where-Object { $_.name -notmatch 'crac|fx|musl' } | Select-Object -First 1
  Write-Host "JDK ${Major}: $($pkg.name)"
  $zip = Join-Path $Root "jdk\$Major.zip"
  Invoke-WebRequest -UseBasicParsing -Uri $pkg.download_url -OutFile $zip
  $tmp = Join-Path $Root "jdk\$Major.tmp"
  if (Test-Path $tmp) { Remove-Item -Recurse -Force $tmp }
  Expand-Archive -Path $zip -DestinationPath $tmp
  $inner = Get-ChildItem $tmp | Select-Object -First 1
  Move-Item $inner.FullName $dir
  Remove-Item -Recurse -Force $tmp, $zip
  return $dir
}

$short = $Sha.Substring(0, 12)
$jdk25 = Ensure-Jdk '25'
$jdk21 = $null
if ($Leg -eq 'jdk21') { $jdk21 = Ensure-Jdk '21' }

# A fresh checkout per commit, on the Windows filesystem. Another commit's folder is removed first.
$coRoot = Join-Path $Root 'co'
New-Item -ItemType Directory -Force -Path $coRoot | Out-Null
Get-ChildItem $coRoot -Directory | Where-Object { $_.Name -ne $short } | ForEach-Object { & cmd.exe /c rd /s /q ("\\?\" + $_.FullName) }  # cmd, not Remove-Item: a Kotlin test class path passes 260 characters
$co = Join-Path $coRoot $short
if (-not (Test-Path (Join-Path $co 'gradlew.bat'))) {
  New-Item -ItemType Directory -Force -Path $co | Out-Null
  & tar.exe -xzf (Join-Path $Root 'in\src.tgz') -C $co
  if ($LASTEXITCODE -ne 0) { throw "tar failed ($LASTEXITCODE)" }
}
Set-Location $co

$env:JAVA_HOME = $jdk25
$env:GRADLE_USER_HOME = Join-Path $Root 'gradle-home'
$env:ORG_GRADLE_PROJECT_version = '0.0.0-gate'
if ($jdk21) { $env:TEST_LAUNCHER_JDK_HOME = $jdk21 }
Remove-Item Env:\GITHUB_ACTIONS -ErrorAction SilentlyContinue

# The DLL (quiche-windows-test-natives) and the rwlock red test (win-rwlock-selftest).
$libDir = Join-Path $co 'quic-quiche\libs\quiche\windows-x64\lib'
New-Item -ItemType Directory -Force -Path $libDir | Out-Null
$dll = Join-Path $Root 'in\natives\quiche_jni.dll'
if ($SkipRwlockSelftest -and (Test-Path $dll)) {
  Copy-Item $dll $libDir -Force
  Write-Host "windows rwlock red test: SKIPPED (-SkipRwlockSelftest: the host's application-control policy blocked the freshly built control.exe)"
} elseif (Test-Path $dll) {
  Copy-Item $dll $libDir -Force
  $self = Join-Path $Root 'in\natives\win-rwlock-selftest'
  & (Join-Path $self 'wrapped.exe'); $wrapped = $LASTEXITCODE
  & (Join-Path $self 'control.exe'); $control = $LASTEXITCODE
  if ($wrapped -ne 0) { Write-Host "ERROR: the wrapped rwlock failed its first use under a forced race"; exit 3 }
  if ($control -eq 0) { Write-Host "ERROR: the control passed, so the wrapped pass proves nothing"; exit 3 }
  Write-Host "windows rwlock red test: wrapped passes, control fails (as required)"
} else { Write-Host "no quiche_jni.dll staged (quick run: :quic-quiche:jvmTest is not run)" }

# The native abort() reporter agent, loaded into every test JVM (review.yaml: Build the native abort() reporter agent).
$agent = Join-Path $Root 'native-abort-agent.jar'
$bash = 'C:\Program Files\Git\bin\bash.exe'
if (Test-Path $bash) {
  $env:PATH = "$jdk25\bin;" + $env:PATH
  & $bash -c ".github/scripts/native-abort-agent.sh '$($agent -replace '\\','/')'"
  if ($LASTEXITCODE -ne 0) { throw "native-abort-agent failed" }
} else { throw "Git for Windows bash not found; cannot build the abort agent" }

# The leg's arguments, as review.yaml's matrix spells them.
$gargs = @('--no-configuration-cache', "--max-workers=$Workers", '--console=plain', '-PquicheJvmBackend=jni')
# -Pname=value arguments travel as ORG_GRADLE_PROJECT_name: PowerShell splits a native argument like -PbufferVersion=7.0.0-x at its first dot.
foreach ($extra in @($ExtraArgs -split ' ' | Where-Object { $_ })) {
  if ($extra -match '^-P([^=]+)=(.*)$') { Set-Item -Path ("Env:ORG_GRADLE_PROJECT_" + $Matches[1]) -Value $Matches[2] } else { $gargs += $extra }
}
if ($Leg -eq 'jdk21') { $gargs += @('-PjvmTestLauncher=21', '-Porg.gradle.java.installations.fromEnv=TEST_LAUNCHER_JDK_HOME') }
if ($Leg -eq 'jfr') {
  $ring = Join-Path $Root 'jfr-ring'
  New-Item -ItemType Directory -Force -Path $ring | Out-Null
  $env:ORG_GRADLE_PROJECT_ciJfrRing = $ring
  $env:ORG_GRADLE_PROJECT_ciJfrRingHome = (Join-Path $co '.github')
  $env:ORG_GRADLE_PROJECT_ciJfrRingBash = $bash
  $env:JFR_RING_DIR = $ring
  $env:JFR_RING_RUNNER = 'dedicated'
  # The ring watcher (jfr-ring.sh start), as the jvm-flight-recorder action arms it.
  $jfrHome = ($co -replace '\\','/')
  $watch = Start-Process -FilePath $bash -ArgumentList @('-c', "'$jfrHome/.github/scripts/jfr-ring.sh' start '$($ring -replace '\\','/')' 600") -PassThru -WindowStyle Hidden
  Write-Host "jfr ring watcher pid $($watch.Id)"
}

Write-Host "=== compile ($Leg)"
& .\gradlew.bat --no-daemon @gargs ':compileTestKotlinJvm' ':tcp:compileTestKotlinJvm' ':quic-quiche:compileTestKotlinJvm'
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$test = if ($Tasks -eq 'quick') { @(':jvmTest', ':tcp:jvmTest') } else { @(':jvmTest', ':tcp:jvmTest', ':quic-quiche:jvmTest') }
Write-Host "=== $($test -join ' ') ($Leg)"
& .\gradlew.bat --no-daemon @gargs @test "-PtestJvmAgent=$agent" --continue
exit $LASTEXITCODE
