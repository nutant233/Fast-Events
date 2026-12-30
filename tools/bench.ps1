param(
    [ValidateSet('Core', 'All')][string]$Suite = 'Core',
    [string[]]$Cases,
    [ValidateRange(1, 100)][int]$Forks = 3,
    [ValidateRange(1, 1000)][int]$Warmup = 6,
    [ValidateRange(1, 1000)][int]$Rounds = 7,
    [ValidateRange(10000, 1000000000)][int]$Posts = 2000000,
    [ValidateRange(10, 10000)][int]$WindowMs = 40,
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$Classpath,
    [string]$CompareClasspath
)
$ErrorActionPreference = 'Stop'
$java = if ($JavaHome) { Join-Path $JavaHome 'bin\java.exe' } else { 'java' }
if (-not $Classpath) {
    $Classpath = & "$PSScriptRoot\build.ps1" -CompileOnly -JavaHome $JavaHome
}
if (-not $Cases) {
    $Cases = @(
        'empty-native','empty-fast','empty-fixed','one-native','one-fast','one-fixed',
        'eight-native','eight-fast','eight-dispatch-only','eight-bus','eight-plain',
        'asm-native','asm-fast','generic-native','generic-fast',
        'multi16-native','multi16-shared','multi16-split','multi16-plain',
        'generation-first','generation-warm','churn-native','churn-fast','churn-impact'
    )
    if ($Suite -eq 'All') {
        $Cases += @(
            'eight-markers-native','eight-markers','arg1-native','arg1-fast',
            'generic-miss-native','generic-miss-fast','wide-native','wide-fast',
            'alt-native','alt-shared','alt-split','alt3-native','alt3-shared','alt3-split',
            'alloc','asm-parse','asm-wrapper-cache','lambda-gen',
            'unregister-all','unregister-one','unregister-n10','unregister-n1000'
        )
    }
}

function Get-Median([double[]]$Values) {
    [array]::Sort($Values)
    $mid = $Values.Length -shr 1
    ($Values[$mid] + $Values[$Values.Length - 1 - $mid]) / 2
}

function Start-BenchProcess($Name, $Libraries) {
    $info = [Diagnostics.ProcessStartInfo]::new()
    $info.FileName = $java
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardInput = $true
    $info.RedirectStandardOutput = $true
    $logger = '-Dlog4j2.loggerContextFactory=org.apache.logging.log4j.simple.SimpleLoggerContextFactory'
    $info.Arguments = "$logger -Dbench.posts=$Posts -Dbench.warmup=$Warmup -Dbench.rounds=$Rounds -Dbench.windowMs=$WindowMs -cp `"$Libraries`" harness.Bench `"$Name`""
    [Diagnostics.Process]::Start($info)
}

function Read-BenchLine($Process, $Prefix) {
    while ($null -ne ($line = $Process.StandardOutput.ReadLine())) {
        if ($line.StartsWith($Prefix)) { return $line }
        if ($line.StartsWith('READY ') -or $line.StartsWith('PAIR ')) { break }
    }
    throw "JVM $($Process.Id) expected '$Prefix', received '$line'. Recompile the benchmark harness."
}

function Invoke-BenchRun($Name, $Control, $Fork) {
    $processes = @()
    $names = @($Name)
    $libs = @($Classpath)
    if ($Control) {
        $names = @($Control, $Name)
        $libs = @($Classpath, $(if ($CompareClasspath) { $CompareClasspath } else { $Classpath }))
    }
    $order = if ($Control -and ($Fork % 2 -eq 0)) { 1,0 } elseif ($Control) { 0,1 } else { 0 }
    $first = $Name -eq 'generation-first'
    $warm = if ($first) { 0 } else { $Warmup }
    $count = if ($first) { 1 } else { $Rounds }
    try {
        foreach ($i in $order) { $processes += Start-BenchProcess $names[$i] $libs[$i] }
        for ($r = -$warm; $r -lt $count; $r++) {
            foreach ($p in $processes) {
                if ((Read-BenchLine $p 'READY ') -ne "READY $r") { throw "Round mismatch for $Name" }
            }
            foreach ($p in $processes) { $p.StandardInput.Write('g') }
        }
        $results = foreach ($p in $processes) {
            $line = Read-BenchLine $p 'PAIR '
            $p.WaitForExit()
            if ($p.ExitCode) { throw "$Name failed with exit code $($p.ExitCode)" }
            $data = $line.Substring(5) | ConvertFrom-Json
            if ($data.operations.Count -ne $count -or $data.elapsedNs.Count -ne $count -or $data.startsUs.Count -ne $count) {
                throw "Incomplete samples for $Name"
            }
            $data
        }
    } finally {
        foreach ($p in $processes) {
            if (-not $p.HasExited) { $p.Kill() }
            $p.Dispose()
        }
    }
    $results = @($results)
    if ($Control -and $order[0] -eq 1) { [array]::Reverse($results) }
    foreach ($data in $results) {
        $times = for ($i = 0; $i -lt $count; $i++) {
            if ($data.operations[$i] -le 0 -or $data.elapsedNs[$i] -le 0) { throw "Invalid sample for $Name" }
            $data.elapsedNs[$i] / $data.operations[$i]
        }
        $data | Add-Member -NotePropertyName Median -NotePropertyValue (Get-Median $times)
    }
    $run = [ordered]@{
        Case = $Name
        Fork = $Fork
        Warmup = $warm
        WindowMs = $WindowMs
        Sample = $results[-1]
    }
    if ($Control) {
        $a, $b = $results
        if ($a.unit -ne $b.unit) { throw "Unit mismatch for $Control and $Name" }
        $run.Control = $Control
        $run.Baseline = $a
        $run.Overlap = @(for ($i = 0; $i -lt $count; $i++) {
            $offset = ($b.startsUs[$i] - $a.startsUs[$i]) * 1000.0
            $left = [double]$a.elapsedNs[$i]
            $right = [double]$b.elapsedNs[$i]
            $common = [math]::Min($left, $offset + $right) - [math]::Max(0.0, $offset)
            if ($common -le 0) { throw "$Name round $i did not overlap $Control" }
            $common / [math]::Max($left, $right)
        })
        $run.DeltaPct = @(for ($i = 0; $i -lt $count; $i++) {
            $ratio = ($b.elapsedNs[$i] / $b.operations[$i]) / ($a.elapsedNs[$i] / $a.operations[$i])
            100 * ($ratio - 1)
        })
        $run.MedianDeltaPct = Get-Median $run.DeltaPct
    }
    [pscustomobject]$run
}

$controls = @{
    'empty-native' = 'empty-fast','empty-fixed'
    'one-native' = 'one-fast','one-fixed'
    'eight-native' = 'eight-fast','eight-dispatch-only','eight-bus','eight-plain','churn-impact'
    'eight-markers-native' = 'eight-markers'
    'asm-native' = 'asm-fast'
    'arg1-native' = 'arg1-fast'
    'generic-native' = 'generic-fast'
    'generic-miss-native' = 'generic-miss-fast'
    'wide-native' = 'wide-fast'
    'multi16-native' = 'multi16-shared','multi16-split','multi16-plain'
    'alt-native' = 'alt-shared','alt-split'
    'alt3-native' = 'alt3-shared','alt3-split'
    'churn-native' = 'churn-fast','dispatcher-churn'
    'unregister-all' = 'unregister-one'
}
$pairs = [ordered]@{}
foreach ($name in $Cases) {
    if ($CompareClasspath) {
        $pairs[$name] = $name
    } elseif (-not ($controls[$name] | Where-Object { $_ -in $Cases })) {
        $pairs[$name] = $controls.Keys | Where-Object { $name -in $controls[$_] }
    }
}

$runs = foreach ($fork in 1..$Forks) {
    foreach ($name in $pairs.Keys) {
        Write-Host "[$fork/$Forks] $($pairs[$name]) / $name"
        Invoke-BenchRun $name $pairs[$name] $fork
    }
}
$dir = Join-Path (Split-Path -Parent $PSScriptRoot) 'build\benchmarks'
New-Item -ItemType Directory -Force -Path $dir | Out-Null
$path = Join-Path $dir ("bench-{0:yyyyMMdd-HHmmss-fff}.json" -f (Get-Date))
ConvertTo-Json -InputObject @($runs) -Depth 5 | Set-Content -Encoding UTF8 $path
Write-Host "Java $(@($runs)[0].Sample.java), raw samples in $path"
foreach ($name in $pairs.Keys) {
    $group = @($runs | Where-Object Case -eq $name)
    $median = Get-Median $group.Sample.Median
    $unit = $group[0].Sample.unit
    if ($pairs[$name]) {
        $baseline = Get-Median $group.Baseline.Median
        $delta = Get-Median $group.MedianDeltaPct
        $overlap = Get-Median $group.Overlap
        '{0,-22} {1,10:0.000} -> {2,10:0.000} ns/{3,-10} {4,7:+0.0;-0.0;0}%  overlap {5:P1}' -f $name, $baseline, $median, $unit, $delta, $overlap
    } else {
        '{0,-22} {1,10:0.000} ns/{2}' -f $name, $median, $unit
    }
}
