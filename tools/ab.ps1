param(
    [Parameter(Mandatory)][string]$Cp,
    [Parameter(Mandatory)][string]$HarnessOut,
    [Parameter(Mandatory)][string]$OldOut,
    [Parameter(Mandatory)][string]$NewOut,
    [int]$Rounds = 5,
    [string]$JavaHome = $env:JAVA_HOME
)

# Keep the implementation ahead of any duplicate production classes in the harness output.
$cases = @('eight-native','one-native','one-fast','eight-fast','asm-fast','arg1-fast','generic-fast','multi16-shared')
& "$PSScriptRoot\bench.ps1" -Cases $cases -Forks $Rounds -JavaHome $JavaHome `
    -Classpath "$OldOut;$HarnessOut;$Cp" -CompareClasspath "$NewOut;$HarnessOut;$Cp"
