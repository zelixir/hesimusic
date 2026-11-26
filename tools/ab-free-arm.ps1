
$ErrorActionPreference = "Stop"
$adb = "$env:ANDROID_HOME\platform-tools\adb.exe"
$Base = "http://127.0.0.1:18765"
function Post([string]$p, $b) { $j = if ($null -eq $b) { "{}" } else { ($b | ConvertTo-Json -Compress) }; Invoke-RestMethod -Method Post -Uri ($Base + $p) -ContentType "application/json" -Body $j -TimeoutSec 30 }
function Get_([string]$p) { Invoke-RestMethod -Uri ($Base + $p) -TimeoutSec 30 }

Post "/debug/mode" @{ mode = "FREE" } | Out-Null
Start-Sleep -Seconds 2
Post "/debug/preview-play" @{ play = $true } | Out-Null
Start-Sleep -Seconds 3
$p = Get_ "/debug/preview"
Write-Output ("FREE after play: pos=" + $p.snapshot.playerPositionMs + " mode=" + $p.snapshot.mode + " play=" + $p.snapshot.isPlaying)
try { Post "/debug/preview-seek" @{ positionMs = 263000 } | Out-Null } catch { Write-Output ("seek err: " + $_.Exception.Message) }
Start-Sleep -Seconds 2
$p = Get_ "/debug/preview"
Write-Output ("FREE after seek: pos=" + $p.snapshot.playerPositionMs + " play=" + $p.snapshot.isPlaying)
Post "/debug/tap" @{ path = "evidence/ab_free.wav"; main = $false } | Out-Null
$rows = @()
for ($k = 0; $k -lt 5; $k++) {
  $q = Get_ "/debug/preview"
  if (-not [bool]$q.snapshot.isPlaying) { throw "FREE stopped" }
  $s = Get_ "/state"
  $rows += [pscustomobject]@{ arm="FREE"; t=$k*2; pos=$q.snapshot.playerPositionMs; echoPeak=[math]::Round([double]$s.pcmEcho.peak,3); echoLag=$s.pcmEcho.lagMs; hold=$s.pcmEcho.holdMs; dup=$s.duplicateWrite.count; wrap=$s.duplicateWrite.wrapCount }
  Start-Sleep -Seconds 2
}
Start-Sleep -Seconds 10
& $adb -s e95221d0 exec-out run-as com.zjr.hesimusic.v2 cat "files/evidence/ab_free.wav" > "e2e-artifacts/ab_free.wav"
Write-Output ("FREE wav bytes=" + (Get-Item "e2e-artifacts/ab_free.wav").Length)
Write-Output "--- FREE arm ---"
$rows | Format-Table -AutoSize | Out-String -Width 140
