# 离线编译 + 运行 harness（不需要 Gradle、不需要 Minecraft，只用本地 gradle 缓存里的 NeoForge bus 8.x）
# 基线：NeoForge 1.21.1 → net.neoforged:bus:8.0.5
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$root = Split-Path -Parent $PSScriptRoot
$cache = Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1'

function Find-Jar([string]$group, [string]$artifact, [string]$version) {
    $dir = Join-Path (Join-Path $cache $group) $artifact
    $hit = Get-ChildItem (Join-Path $dir $version) -Recurse -File -Filter "$artifact-$version.jar" -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -notlike '*sources*' -and $_.Name -notlike '*javadoc*' } |
        Select-Object -First 1
    if (-not $hit) { throw "missing $group`:$artifact`:$version in gradle cache" }
    $hit.FullName
}

$core = @(
    (Find-Jar 'net.neoforged' 'bus' '8.0.5'),
    (Find-Jar 'cpw.mods' 'modlauncher' '11.0.5'),
    (Find-Jar 'net.neoforged.fancymodloader' 'loader' '4.0.42'),
    (Find-Jar 'cpw.mods' 'securejarhandler' '3.0.8'),
    (Find-Jar 'org.ow2.asm' 'asm' '9.7.1'),
    (Find-Jar 'org.ow2.asm' 'asm-tree' '9.7.1'),
    (Find-Jar 'org.ow2.asm' 'asm-analysis' '9.7.1'),
    (Find-Jar 'org.ow2.asm' 'asm-util' '9.7.1'),
    (Find-Jar 'org.apache.logging.log4j' 'log4j-api' '2.17.1'),
    (Find-Jar 'org.jetbrains' 'annotations' '13.0')
)
# 运行时需要 bus 的传递依赖
$runtime = @((Find-Jar 'net.jodah' 'typetools' '0.6.3'))
$cp = ($core -join ';')
$cpRun = (($core + $runtime) -join ';')
Set-Content (Join-Path $PSScriptRoot 'cp.txt') $cp -Encoding ascii

$out = Join-Path $PSScriptRoot 'out'
Remove-Item $out -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory $out | Out-Null

$sources = @()
$sources += Get-ChildItem (Join-Path $root 'src\main\java') -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$sources += Get-ChildItem (Join-Path $PSScriptRoot 'src') -Recurse -Filter *.java | ForEach-Object { $_.FullName }

Write-Host "compiling $($sources.Count) sources (bus 8.0.5) ..."
& javac --release 21 -encoding UTF-8 -proc:none -cp $cp -d $out $sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

$tests = @(
    'harness.Harness', 'harness.PostRewriteCheck', 'harness.RaceCheck',
    'harness.CancelCheck', 'harness.CacheConsistencyCheck', 'harness.TrackingBusCheck',
    'harness.BusDifferentialCheck', 'io.github.nutant.fastevents.HolderCacheCheck',
    'io.github.nutant.fastevents.StateDependencyCheck', 'io.github.nutant.fastevents.Pr38Check'
)
foreach ($test in $tests) {
    & java -cp "$cpRun;$out" $test
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
& java '-Dfastevents.steps=0' -cp "$cpRun;$out" harness.BusDifferentialCheck
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& java '-Deventbus.checkTypesOnDispatch=true' -cp "$cpRun;$out" harness.BusDifferentialCheck dispatch-checks-only
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
if ($env:NEOFORGE_UNIVERSAL) {
    & java -cp "$cpRun;$out" harness.NeoForgeRewriteCheck $env:NEOFORGE_UNIVERSAL
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
