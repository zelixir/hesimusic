
$ErrorActionPreference = "Stop"
$adb = "$env:ANDROID_HOME\platform-tools\adb.exe"
$Base = "http://127.0.0.1:18765"

function Post([string]$p, $b) {
    $json = if ($null -eq $b) { "{}" } else { ($b | ConvertTo-Json -Compress) }
    Invoke-RestMethod -Method Post -Uri ($Base + $p) -ContentType "application/json" -Body $json -TimeoutSec 30
}
function Get_( [string]$p) { Invoke-RestMethod -Uri ($Base + $p) -TimeoutSec 30 }

function WaitPlaying([int]$timeoutSec = 20) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    while ((Get-Date) -lt $deadline) {
        $p = Get_ "/debug/preview"
        if ([bool]$p.snapshot.isPlaying) { return $p.snapshot }
        Start-Sleep -Milliseconds 300
    }
    throw "preview never started"
}

function Capture([string]$tag) {
    Post "/debug/tap" @{ path = "evidence/$tag.wav"; main = $false } | Out-Null
    Start-Sleep -Seconds 20
    & $adb -s e95221d0 exec-out run-as com.zjr.hesimusic.v2 cat "files/evidence/$tag.wav" > "e2e-artifacts/$tag.wav"
    $len = (Get-Item "e2e-artifacts/$tag.wav").Length
    return $len
}

function Sample([string]$arm) {
    $rows = @()
    for ($k = 0; $k -lt 5; $k++) {
        $p = Get_ "/debug/preview"
        if (-not [bool]$p.snapshot.isPlaying) { throw "$arm stopped" }
        $s = Get_ "/state"
        $rows += [pscustomobject]@{
            arm = $arm; t = $k * 2; pos = $p.snapshot.playerPositionMs
            echoPeak = [math]::Round([double]$s.pcmEcho.peak, 3)
            echoLag = $s.pcmEcho.lagMs
            hold = $s.pcmEcho.holdMs
            dup = $s.duplicateWrite.count
            wrap = $s.duplicateWrite.wrapCount
        }
        Start-Sleep -Seconds 2
    }
    return $rows
}

$all = @()

# ---- Arm A: SEAM ----
Post "/debug/candidate" @{ index = 3 } | Out-Null
Start-Sleep -Seconds 2
Post "/debug/mode" @{ mode = "SEAM" } | Out-Null
Start-Sleep -Seconds 2
Post "/debug/preview-seek" @{ positionMs = 263000 } | Out-Null
Start-Sleep -Seconds 2
Post "/debug/preview-play" @{ play = $true } | Out-Null
$snap = WaitPlaying
Write-Output ("A SEAM playing pos=" + $snap.playerPositionMs + " mode=" + $snap.mode)
$all += Sample "SEAM"
$aBytes = Capture "ab_seam"
Write-Output ("A SEAM wav bytes=" + $aBytes)

# ---- Arm B: FREE, same material (B-3000ms) ----
Post "/debug/preview-play" @{ play = $false } | Out-Null
Start-Sleep -Seconds 1
Post "/debug/mode" @{ mode = "FREE" } | Out-Null
Start-Sleep -Seconds 2
$seek = Post "/debug/preview-seek" @{ positionMs = 263000 }
$pA = Get_ "/debug/preview"
Write-Output ("B seek result pos=" + $pA.snapshot.playerPositionMs + " mode=" + $pA.snapshot.mode)
Post "/debug/preview-play" @{ play = $true } | Out-Null
$snap = WaitPlaying
Write-Output ("B FREE playing pos=" + $snap.playerPositionMs + " mode=" + $snap.mode)
$all += Sample "FREE"
$bBytes = Capture "ab_free"
Write-Output ("B FREE wav bytes=" + $bBytes)

Write-Output "--- summary ---"
$all | Format-Table -AutoSize | Out-String -Width 140
