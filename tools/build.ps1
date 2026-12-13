# Offline compile and run the harness without Gradle or Minecraft.
# Forge 1.18.2 uses eventbus 5.0.3; also verify named listeners.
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
    (Find-Jar 'net.minecraftforge' 'eventbus' '5.0.3'),
    (Find-Jar 'cpw.mods' 'modlauncher' '9.1.3'),
    (Find-Jar 'org.apache.logging.log4j' 'log4j-api' '2.17.1'),
    (Find-Jar 'org.ow2.asm' 'asm' '9.7.1'),
    (Find-Jar 'org.ow2.asm' 'asm-tree' '9.7.1'),
    (Find-Jar 'org.ow2.asm' 'asm-analysis' '9.7.1'),
    (Find-Jar 'org.jetbrains' 'annotations' '13.0'),
    (Find-Jar 'net.jodah' 'typetools' '0.6.3'),
    (Find-Jar 'net.minecraftforge' 'forgespi' '4.0.15-4.x'),
    (Find-Jar 'cpw.mods' 'securejarhandler' '2.1.10')
)
$cp = $jars -join ';'
Set-Content (Join-Path $PSScriptRoot 'cp.txt') $cp -Encoding ascii

$out = Join-Path $PSScriptRoot 'out'
Remove-Item $out -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory $out | Out-Null

$sources = @()
$sources += Get-ChildItem (Join-Path $root 'src\main\java') -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$sources += Get-ChildItem (Join-Path $PSScriptRoot 'src') -Recurse -Filter *.java | ForEach-Object { $_.FullName }

Write-Host "compiling $($sources.Count) sources (eventbus 5.0.3) ..."
& javac --release 17 -encoding UTF-8 -proc:none -cp $cp -d $out $sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "running harness (eventbus 5.0.3) ..."
& java -cp "$cp;$out" harness.Harness @args
$rc1 = $LASTEXITCODE

Write-Host ""
Write-Host "running harness (eventbus 5.0.3, -Deventbus.namelisteners=true) ..."
& java '-Deventbus.namelisteners=true' -cp "$cp;$out" harness.Harness
$rc3 = $LASTEXITCODE

Write-Host ""
Write-Host "running concurrency check (posts from several threads during listener changes) ..."
& java -cp "$cp;$out" harness.RaceCheck
$rc4 = $LASTEXITCODE

& java '-Deventbus.checkTypesOnDispatch=true' -cp "$cp;$out" io.github.nutant.fastevents.CacheConsistencyCheck
$rc4 = $rc4 -bor $LASTEXITCODE
& java -cp "$cp;$out" io.github.nutant.fastevents.WrappedDispatchCheck
$rc4 = $rc4 -bor $LASTEXITCODE
& java '-Deventbus.namelisteners=true' -cp "$cp;$out" io.github.nutant.fastevents.WrappedDispatchCheck
$rc4 = $rc4 -bor $LASTEXITCODE

Write-Host ""
if ($env:FASTEVENTS_SKIP_BENCH -ne '1') {
Write-Host "bench (one JVM per case):"
$cases = @('eight-native','eight-fast','eight-markers','eight-dispatch-only','alloc','asm-native','asm-fast','arg1-native','arg1-fast','generic-native','generic-fast','alt-native','alt-shared','alt-split','alt3-native','alt3-shared','alt3-split','multi16-native','multi16-shared','multi16-split','asm-parse','asm-wrapper-gen','lambda-gen','unregister-all','unregister-one')
foreach ($c in $cases) {
    Write-Host ("  [" + $c + "]")
    & java -cp "$cp;$out" harness.Bench $c | Where-Object { $_ -match 'ns/' }
    $rc4 = $rc4 -bor $LASTEXITCODE
}
}

Write-Host ("rc1=" + $rc1 + " rc3=" + $rc3 + " rc4=" + $rc4)
exit ($rc1 -bor $rc3 -bor $rc4)
