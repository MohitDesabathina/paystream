param([ValidateSet('evidence','target')][string]$Capture='evidence')
$ErrorActionPreference='Stop'
$run=[guid]::NewGuid().ToString('N')
$env:JAVA_TOOL_OPTIONS="-Dpay.probe=true -Dpay.testId=$run"
$id=[guid]::NewGuid().ToString()
foreach($round in 1,2){
 $start=Get-Date
 $log="evidence\$run-$round.log"
 $psi=New-Object System.Diagnostics.ProcessStartInfo
 $psi.FileName=$env:ComSpec
 $psi.Arguments="/d /c run.bat > $log 2>&1"
 $psi.WorkingDirectory=$pwd.Path
 $psi.UseShellExecute=$false
 $psi.CreateNoWindow=$true
 $proc=[Diagnostics.Process]::Start($psi)
 $signal=$null
 try {
  for($i=0;$i -lt 180;$i++){
   if($proc.HasExited){Get-Content $log -Tail 20; throw 'Launcher exited'}
   $signal=Get-ChildItem .runtime -Filter "probe-$run-*" | Where-Object {$_.LastWriteTime -gt $start -and $_.Name -match '^probe-[a-f0-9]+-\d+$' -and $_.Length} | Select-Object -First 1
   if($signal){break}
   Start-Sleep -Milliseconds 500
  }
  if(!$signal){throw 'Startup timeout'}
  $url="http://127.0.0.1:$(Get-Content $signal.FullName)"
  function Submit-Example($uuid,$merchant,$scenario,$cents){
   Invoke-RestMethod "$url/api/charge" -Method Post -ContentType application/json -Headers @{'X-Lab'='local'} -Body (@{key=$uuid;merchant=$merchant;scenario=$scenario;cents=$cents}|ConvertTo-Json) | Out-Null
  }
  if($round -eq 1){
   Submit-Example $id shop-1 TIMEOUT 4300
   Submit-Example ([guid]::NewGuid().ToString()) shop-2 DUPLICATE 1511
   Submit-Example ([guid]::NewGuid().ToString()) shop-3 DECLINE 3100
   Submit-Example ([guid]::NewGuid().ToString()) shop-4 UNCERTAIN 2400
   Submit-Example ([guid]::NewGuid().ToString()) shop-5 APPROVE 900000
  }
  Submit-Example $id shop-1 TIMEOUT 4300
  for($i=0;$i -lt 40;$i++){
   $state=Invoke-RestMethod "$url/api"
   if(!$state.pending){break}
   Start-Sleep -Milliseconds 500
  }
  if($state.net -ne 5811 -or $state.items.Count -ne 5 -or $state.pending){throw 'State mismatch'}
  Write-Output "Round $round net 5811, five payments, Kafka drained"
  if($round -eq 2){
   foreach($mode in 'light','dark'){
    $edge='C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe'
    $argsList="--headless --disable-gpu --disable-background-networking --no-first-run --user-data-dir=""$pwd\.runtime\$run-$mode"" --window-size=1400,950 --virtual-time-budget=3000 --screenshot=""$pwd\$Capture\$mode.png"" $url/#$mode"
    $browser=Start-Process -FilePath $edge -WindowStyle Hidden -ArgumentList $argsList -PassThru
    if(!$browser.WaitForExit(30000) -or !(Test-Path "$Capture/$mode.png")){throw 'Capture failed'}
   }
  }
 } finally {
  if($signal){New-Item -ItemType File ($signal.FullName+'.stop') | Out-Null}
  if(!$proc.WaitForExit(30000)){throw 'Shutdown timeout'}
  Write-Output "Launcher exit $($proc.ExitCode) in $(((Get-Date)-$start).TotalSeconds)s $log"
  if($proc.ExitCode -ne 0){throw 'Launcher failed'}
 }
}
