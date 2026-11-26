
$ErrorActionPreference = "Continue"
$adb = "$env:ANDROID_HOME\platform-tools\adb.exe"
$Base = "http://127.0.0.1:18765"
$serial = "e95221d0"

function Await([scriptblock]$cond, [string]$what, [int]$timeoutSec = 30) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    while ((Get-Date) -lt $deadline) { try { if (& $cond) { return $true } } catch { } ; Start-Sleep -Milliseconds 400 }
    Write-Output ("TIMEOUT: " + $what); return $false
}

Write-Output "== 0. device =="
$devs = & $adb devices
Write-Output ($devs -join " ")
if (-not ($devs -match $serial)) { Write-Output "device $serial not connected - abort"; exit 1 }

Write-Output "== 1. install =="
& $adb -s $serial push app/build/outputs/apk/v2/debug/app-v2-debug.apk /data/local/tmp/v2.apk 2>&1 | Out-Null
& $adb -s $serial shell pm install -r -t /data/local/tmp/v2.apk 2>&1 | Select-Object -Last 1
$ver = (& $adb -s $serial shell dumpsys package com.zjr.hesimusic.v2 | Select-String "versionName" | Select-Object -First 1)
Write-Output $ver

Write-Output "== 2. launch + forward =="
& $adb -s $serial shell am force-stop com.zjr.hesimusic.v2 | Out-Null
& $adb -s $serial shell monkey -p com.zjr.hesimusic.v2 -c android.intent.category.LAUNCHER 1 2>&1 | Out-Null
Start-Sleep -Seconds 14
& $adb -s $serial forward --remove-all 2>$null | Out-Null
& $adb -s $serial forward tcp:18765 tcp:8765 | Out-Null

Write-Output "== 3. playback must work (hard gate) =="
Invoke-RestMethod -Method Post -Uri "$Base/debug/reconnect" -ContentType "application/json" -Body "{}" -TimeoutSec 20 | Out-Null
Invoke-RestMethod -Method Post -Uri "$Base/navigate" -ContentType "application/json" -Body '{"route":"loop/41017"}' -TimeoutSec 20 | Out-Null
Start-Sleep -Seconds 6
$ok = Await { ((Invoke-RestMethod -Uri "$Base/debug/ui" -TimeoutSec 8).candidatesCount) -ge 3 } "candidates"
if (-not $ok) { Write-Output "ABORT: analysis page not ready"; exit 1 }
Invoke-RestMethod -Method Post -Uri "$Base/debug/candidate" -ContentType "application/json" -Body '{"index":3}' -TimeoutSec 20 | Out-Null
Invoke-RestMethod -Method Post -Uri "$Base/debug/mode" -ContentType "application/json" -Body '{"mode":"SEAM"}' -TimeoutSec 20 | Out-Null
Start-Sleep -Seconds 2
Invoke-RestMethod -Method Post -Uri "$Base/debug/preview-play" -ContentType "application/json" -Body '{"play":true}' -TimeoutSec 20 | Out-Null
$playing = Await { [bool](Invoke-RestMethod -Uri "$Base/debug/preview" -TimeoutSec 8).snapshot.isPlaying } "preview playing"
if (-not $playing) { Write-Output "ABORT: preview did not start - do not read any metric"; exit 1 }
$p = Invoke-RestMethod -Uri "$Base/debug/preview" -TimeoutSec 8
Write-Output ("playing=true pos=" + $p.snapshot.playerPositionMs + " mode=" + $p.snapshot.mode + " engine=" + $p.snapshot.engine)

Write-Output "== 4. guard off: metrics =="
for ($i = 0; $i -lt 4; $i++) {
    $s = Invoke-RestMethod -Uri "$Base/state" -TimeoutSec 10
    Write-Output ("  t" + ($i*2) + "s dup=" + $s.duplicateWrite.count + " wrap=" + $s.duplicateWrite.wrapCount +
        " echo=" + [math]::Round([double]$s.pcmEcho.peak,3) + "@" + $s.pcmEcho.lagMs +
        " guard=" + $s.seamGuard.guardMs + " alive=" + $s.audioTrack.alive)
    Start-Sleep -Seconds 2
}
Write-Output "== done: now listen (guard off), then repeat with hesi_seam_guard_ms=400 =="
