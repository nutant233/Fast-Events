param([switch]$CompileOnly, [string]$JavaHome = $env:JAVA_HOME)
# 离线编译 + 运行 harness（不需要 Gradle、不需要 Minecraft）
# 基线：1.20.1 最新 Forge（47.4.x → eventbus 6.0.3）；另外用 eventbus 6.0.5 再跑一遍做兼容验证
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$root = Split-Path -Parent $PSScriptRoot
$javac = if ($JavaHome) { Join-Path $JavaHome 'bin\javac.exe' } else { 'javac' }
$java = if ($JavaHome) { Join-Path $JavaHome 'bin\java.exe' } else { 'java' }
$cache = Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1'

function Find-Jar([string]$group, [string]$artifact, [string]$version) {
    $dir = Join-Path (Join-Path $cache $group) $artifact
    $hit = Get-ChildItem (Join-Path $dir $version) -Recurse -File -Filter "$artifact-$version.jar" -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if (-not $hit) { throw "missing $group`:$artifact`:$version in gradle cache" }
    $hit.FullName
}

$jars = @(
    (Find-Jar 'it.unimi.dsi' 'fastutil' '8.5.6'),
    (Find-Jar 'net.minecraftforge' 'eventbus' '6.0.3'),
    (Find-Jar 'cpw.mods' 'modlauncher' '10.0.8'),
    (Find-Jar 'org.apache.logging.log4j' 'log4j-api' '2.17.1'),
    (Find-Jar 'org.ow2.asm' 'asm' '9.7.1'),
    (Find-Jar 'org.ow2.asm' 'asm-tree' '9.7.1'),
    (Find-Jar 'org.ow2.asm' 'asm-analysis' '9.7.1'),
    (Find-Jar 'org.jetbrains' 'annotations' '13.0'),
    (Find-Jar 'net.jodah' 'typetools' '0.6.3'),
    (Find-Jar 'net.minecraftforge' 'forgespi' '6.0.0'),
    (Find-Jar 'org.spongepowered' 'mixin' '0.8.5'),
    (Find-Jar 'cpw.mods' 'securejarhandler' '2.1.10')
)
$cp = $jars -join ';'
Set-Content (Join-Path $PSScriptRoot 'cp.txt') $cp -Encoding ascii

# 兼容用的 classpath：把 eventbus 6.0.3 换成 6.0.5（老版本 Forge 带的是它）
$cpCompat = $cp
try {
    $old = Find-Jar 'net.minecraftforge' 'eventbus' '6.0.5'
    $cpCompat = ($cp -split ';' | ForEach-Object { if ($_ -match 'eventbus-6\.0\.3\.jar') { $old } else { $_ } }) -join ';'
} catch {
    Write-Host "(eventbus 6.0.5 not cached, skip compat run)"
}

$out = Join-Path $PSScriptRoot 'out'
Remove-Item $out -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory $out | Out-Null

$sources = @()
$sources += Get-ChildItem (Join-Path $root 'src\main\java') -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$sources += Get-ChildItem (Join-Path $PSScriptRoot 'src') -Recurse -Filter *.java | ForEach-Object { $_.FullName }

Write-Host "compiling $($sources.Count) sources (eventbus 6.0.3) ..."
& $javac --release 17 -encoding UTF-8 -proc:none -cp $cp -d $out $sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
if ($CompileOnly) { return "$cp;$out" }

Write-Host "running harness (eventbus 6.0.3) ..."
& $java -cp "$cp;$out" harness.Harness
$rc1 = $LASTEXITCODE

Write-Host ""
Write-Host "running harness (eventbus 6.0.5, compat) ..."
& $java -cp "$cpCompat;$out" harness.Harness
$rc2 = $LASTEXITCODE

Write-Host ""
Write-Host "running harness (eventbus 6.0.3, -Deventbus.namelisteners=true) ..."
& $java '-Deventbus.namelisteners=true' -cp "$cp;$out" harness.Harness
$rc3 = $LASTEXITCODE

Write-Host ""
Write-Host "running concurrency check (posts from several threads while registrations clear the cache) ..."
& $java -cp "$cp;$out" harness.RaceCheck
$rc4 = $LASTEXITCODE
& $java -cp "$cp;$out" harness.LpScenario
$rc4 = $rc4 -bor $LASTEXITCODE
foreach ($test in @('CacheConsistencyCheck', 'WrappedDispatchCheck', 'CancelCostCheck', 'IndependentBusCheck')) {
    foreach ($libs in @($cp, $cpCompat)) {
        & $java '-Xverify:all' -cp "$libs;$out" "io.github.nutant.fastevents.$test"
        $rc4 = $rc4 -bor $LASTEXITCODE
    }
}
if ($env:FORGE_UNIVERSAL) {
    & $java '-Xverify:all' -cp "$cp;$out" harness.ForgeRewriteCheck $env:FORGE_UNIVERSAL
    $rc4 = $rc4 -bor $LASTEXITCODE
}

Write-Host ""
if (-not $env:FE_SKIP_BENCH) {
    & "$PSScriptRoot\bench.ps1" -Classpath "$cp;$out" -JavaHome $JavaHome -Forks 1 -Suite All
}

Write-Host ("rc1=" + $rc1 + " rc2=" + $rc2 + " rc3=" + $rc3 + " rc4=" + $rc4)
exit ($rc1 -bor $rc2 -bor $rc3 -bor $rc4)
