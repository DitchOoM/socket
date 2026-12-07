# round.ps1 <round>: one interleaved round of loop vs nio2 on this Windows host. Backend order flips each round.
param([int]$Round, [string]$Base = 'C:\Users\rbehe\winbench', [string]$JavaExe = '')
$ErrorActionPreference = 'Continue'
$B = $Base; $OUT = "$B\out"; New-Item -ItemType Directory -Force $OUT | Out-Null
if ($JavaExe) { $JAVA = $JavaExe } else { $JAVA = (Get-ChildItem C:\Users\rbehe\jdks\zulu25*\bin\java.exe).FullName }
$JAR = "$B\bench.jar"; $KS = "$B\tls.p12"
$FL = @('--enable-native-access=ALL-UNNAMED','-Xms512m','-Xmx512m')
if ($Round % 2 -eq 1) { $backs = @('nio2','loop') } else { $backs = @('loop','nio2') }
foreach ($b in $backs) {
  $cell = "r$Round-$b"; $o = "$OUT\$cell.txt"
  "== $cell $(Get-Date -Format T)" | Out-File $o
  $prop = "-Dsocket.jvm.tcp=$b"
  foreach ($tls in 0,1) {
    $pf = "$OUT\$cell-peer$tls.txt"
    $p = Start-Process $JAVA -ArgumentList @('-cp',$JAR,'com.ditchoom.socket.benchmark.WinTcpBench','peer',"$tls",$KS) -RedirectStandardOutput $pf -RedirectStandardError "$pf.err" -PassThru -WindowStyle Hidden
    Start-Sleep -Seconds 3
    $port = ((Get-Content $pf | Select-Object -First 1) -split ' ')[1]
    $bulk = if ($tls -eq 0) { 1024 } else { 256 }
    foreach ($m in @(@('rtt',64),@('rtt',1024),@('bulk',$bulk),@('setup',200))) {
      $r = & $JAVA @FL $prop -cp $JAR com.ditchoom.socket.benchmark.WinTcpBench $m[0] "$tls" $port $m[1] 2>&1 | Where-Object { $_ -match '^(RTT|BULK|SETUP|TRANSPORT)|Exception' }
      "tls=$tls $r" | Out-File $o -Append
    }
    Stop-Process -Id $p.Id -Force
  }
  # JMH plain (short, same shape as the Linux note) and Many 256
  & $JAVA @FL -jar $JAR 'benchmark\.(TcpRoundTrip|TcpBurst)\.' -p backend=$b -f 1 -wi 4 -i 6 -w 1 -r 1 -to 60s -prof gc -rf json -rff "$OUT\jmh-$cell.json" > "$OUT\jmh-$cell.txt" 2>&1
  & $JAVA @FL $prop '-Dconns=128' '-Dsecs=6' '-Dbackend=nio2' -cp $JAR com.ditchoom.socket.benchmark.ManyConnectionEcho > "$OUT\many-$cell.txt" 2>&1
}
"ROUND-DONE $Round" | Out-File "$OUT\done-$Round.txt"
