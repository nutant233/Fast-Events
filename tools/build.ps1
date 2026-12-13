# 离线编译 + 运行 harness（不需要 Gradle、不需要 Minecraft）
# 基线：1.19.2 最新 Forge（43.5.x → eventbus 6.0.3）；另外用 eventbus 6.0.5 再跑一遍做兼容验证
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$root = Split-Path -Parent $PSScriptRoot
$cache = Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1'
$local = Join-Path $PSScriptRoot 'deps'

function Find-Jar([string]$group, [string]$artifact, [string]$version) {
    $candidates = @(
        (Join-Path $cache (Join-Path $group $artifact)),
        (Join-Path $local (Join-Path $group $artifact))
    )
    foreach ($dir in $candidates) {
        $hit = Get-ChildItem (Join-Path $dir $version) -Recurse -File -Filter "$artifact-$version.jar" -ErrorAction SilentlyContinue |
            Select-Object -First 1
        if ($hit) { return $hit.FullName }
    }
    throw "missing $group`:$artifact`:$version (gradle cache and tools\deps)"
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

# 兼容用的 classpath：把 eventbus 6.0.3 换成 6.0.5（1.20.1 早期 Forge 带的是它）
$cpCompat = $cp
try {
    $old = Find-Jar 'net.minecraftforge' 'eventbus' '6.0.5'
    $cpCompat = ($cp -split ';' | ForEach-Object { if ($_ -match 'eventbus-6\.0\.3\.jar') { $old } else { $_ } }) -join ';'
} catch {
    Write-Host "(eventbus 6.0.5 not available, skip compat run)"
}

$out = Join-Path $PSScriptRoot 'out'
Remove-Item $out -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory $out | Out-Null

$sources = @()
$sources += Get-ChildItem (Join-Path $root 'src\main\java') -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$sources += Get-ChildItem (Join-Path $PSScriptRoot 'src') -Recurse -Filter *.java | ForEach-Object { $_.FullName }

Write-Host "compiling $($sources.Count) sources (eventbus 6.0.3) ..."
& javac --release 17 -encoding UTF-8 -proc:none -cp $cp -d $out $sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "running harness (eventbus 6.0.3) ..."
& java -cp "$cp;$out" harness.Harness
$rc1 = $LASTEXITCODE

Write-Host ""
Write-Host "running harness (eventbus 6.0.5, compat) ..."
& java -cp "$cpCompat;$out" harness.Harness
$rc2 = $LASTEXITCODE

Write-Host ""
Write-Host "running harness (eventbus 6.0.3, -Deventbus.namelisteners=true) ..."
& java '-Deventbus.namelisteners=true' -cp "$cp;$out" harness.Harness
$rc3 = $LASTEXITCODE

Write-Host ""
Write-Host "running concurrency check (posts from several threads while registrations clear the cache) ..."
& java -cp "$cp;$out" harness.RaceCheck
$rc4 = $LASTEXITCODE
& java -cp "$cp;$out" harness.LpScenario
$rc4 = $rc4 -bor $LASTEXITCODE
foreach ($test in @('CacheConsistencyCheck', 'WrappedDispatchCheck', 'CancelCostCheck', 'IndependentBusCheck')) {
    foreach ($libs in @($cp, $cpCompat)) {
        & java '-Xverify:all' -cp "$libs;$out" "io.github.nutant.fastevents.$test"
        $rc4 = $rc4 -bor $LASTEXITCODE
    }
}
if ($env:FORGE_UNIVERSAL) {
    & java '-Xverify:all' -cp "$cp;$out" harness.ForgeRewriteCheck $env:FORGE_UNIVERSAL
    $rc4 = $rc4 -bor $LASTEXITCODE
}

Write-Host ""
Write-Host "bench: one case per JVM"
$cases = @('eight-native','eight-fast','eight-markers','eight-dispatch-only','alloc','asm-native','asm-fast','arg1-native','arg1-fast','generic-native','generic-fast','alt-native','alt-shared','alt-split','alt3-native','alt3-shared','alt3-split','multi16-native','multi16-shared','multi16-split','asm-parse','asm-wrapper-gen','lambda-gen','unregister-all','unregister-one')
if ($env:FE_SKIP_BENCH) { $cases = @() }
foreach ($c in $cases) {
    Write-Host ("  [" + $c + "]")
    & java -cp "$cp;$out" harness.Bench $c | Where-Object { $_ -match 'ns/' }
}

Write-Host ("rc1=" + $rc1 + " rc2=" + $rc2 + " rc3=" + $rc3 + " rc4=" + $rc4)
exit ($rc1 -bor $rc2 -bor $rc3 -bor $rc4)
