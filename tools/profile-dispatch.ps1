$ErrorActionPreference='Stop'
$java='C:\Program Files\Zulu\zulu-21\bin\java.exe'
$cp=(Get-Content tools\cp.txt -Raw).Trim()
$tt=Get-ChildItem "$env:USERPROFILE\.gradle\caches\modules-2\files-2.1\net.jodah\typetools\0.6.3" -Recurse -Filter typetools-0.6.3.jar|Select-Object -First 1
$cp="$cp;$($tt.FullName);tools\out"
New-Item -ItemType Directory -Force build\jfr|Out-Null
foreach($mode in @('native','bus','holder')){
  $file="build/jfr/$mode.jfr"
  $arg="-XX:StartFlightRecording=filename=$file,settings=profile,dumponexit=true"
  $proc=Start-Process -FilePath $java -ArgumentList @($arg,'-cp',$cp,'harness.ProfileDispatch',$mode) -Wait -PassThru -RedirectStandardOutput "build\jfr/$mode.log" -RedirectStandardError "build\jfr/$mode-error.log"
  if($proc.ExitCode -ne 0){throw "JFR workload failed: $mode exit=$($proc.ExitCode)"}
  & 'C:\Program Files\Zulu\zulu-21\bin\jfr.exe' summary $file > "build\jfr/$mode-summary.txt"
}
