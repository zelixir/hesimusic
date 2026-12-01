$adb="$env:ANDROID_HOME\platform-tools\adb.exe"; $s="e95221d0"; $B="http://127.0.0.1:18765"
& $adb -s $s shell am force-stop com.zjr.hesimusic.v2
& $adb -s $s push app/build/outputs/apk/v2/debug/app-v2-debug.apk /data/local/tmp/v2.apk 2>&1 | Out-Null
& $adb -s $s shell pm install -r -t /data/local/tmp/v2.apk 2>&1 | Select-Object -Last 1
& $adb -s $s shell am start -n com.zjr.hesimusic.v2/com.zjr.hesimusic.MainActivity 2>&1 | Out-Null
Start-Sleep -Seconds 16
& $adb -s $s forward --remove-all 2>$null | Out-Null; & $adb -s $s forward tcp:18765 tcp:8765 | Out-Null
try { Invoke-RestMethod -Method Post -Uri "$B/debug/reconnect" -ContentType "application/json" -Body "{}" -TimeoutSec 10 | Out-Null } catch { "reconnect fail" }
Invoke-RestMethod -Method Post -Uri "$B/navigate" -ContentType "application/json" -Body (ConvertTo-Json -Compress @{ route = "loop/41017" }) -TimeoutSec 30 | Out-Null
Start-Sleep -Seconds 8
Invoke-RestMethod -Method Post -Uri "$B/debug/candidate" -ContentType "application/json" -Body (ConvertTo-Json -Compress @{ index = 3 }) -TimeoutSec 25 | Out-Null
Invoke-RestMethod -Method Post -Uri "$B/debug/mode" -ContentType "application/json" -Body (ConvertTo-Json -Compress @{ mode = "SEAM" }) -TimeoutSec 15 | Out-Null
Start-Sleep -Seconds 5
$p = Invoke-RestMethod -Uri "$B/debug/preview" -TimeoutSec 10
"mode=" + $p.snapshot.mode + " a=" + $p.snapshot.windowA_ms + " b=" + $p.snapshot.windowB_ms + " displayMs=" + $p.snapshot.displayMs + " expectB-3000=" + ($p.snapshot.windowB_ms - 3000)