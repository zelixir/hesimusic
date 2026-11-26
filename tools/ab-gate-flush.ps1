
$ErrorActionPreference = "Stop"
$Base = "http://127.0.0.1:18765"
$ErrorActionPreference = "Continue"

function Post([string]$p, $b) {
    $j = if ($null -eq $b) { "{}" } else { ($b | ConvertTo-Json -Compress) }
    try { Invoke-RestMethod -Method Post -Uri ($Base + $p) -ContentType "application/json" -Body $j -TimeoutSec 20 } catch { $null }
}
function Get_([string]$p) { try { Invoke-RestMethod -Uri ($Base + $p) -TimeoutSec 12 } catch { $null } }

function EnsurePlaying {
    $u = Get_ "/debug/ui"
    if ($null -eq $u) { return $false }
    if (-not $u.isPlaying) { Post "/debug/preview-play" @{ play = $true } | Out-Null; Start-Sleep -Seconds 3 }
    $p = Get_ "/debug/preview"
    if ($null -eq $p) { return $false }
    return [bool]$p.snapshot.isPlaying
}

function RunArm([bool]$enabled, [int]$runs) {
    Post "/debug/gate-flush" @{ enabled = $enabled } | Out-Null
    Start-Sleep -Milliseconds 500
    $state = Get_ "/debug/gate-flush"
    Write-Output ("=== flushOnClaim=" + $enabled + " (runtime flushCalls=" + $state.flushCalls + ") ===")
    $rows = @()
    for ($r = 1; $r -le $runs; $r++) {
        Post "/debug/mode" @{ mode = "SEAM" } | Out-Null
        Start-Sleep -Seconds 2
        if (-not (EnsurePlaying)) { Write-Output ("  run " + $r + " SKIPPED: not playing"); continue }
        $peaks = @()
        for ($k = 0; $k -lt 4; $k++) {
            $s = Get_ "/state"
            if ($null -eq $s) { break }
            $peaks += [double]$s.pcmEcho.peak
            Start-Sleep -Seconds 2
        }
        $st = Get_ "/debug/gate-flush"
        $rows += [pscustomobject]@{
            run = $r
            flushCalls = $st.flushCalls
            lastFlushOk = $st.lastFlushOk
            skipped = $st.skipped
            echoMax = if ($peaks.Count) { [math]::Round(($peaks | Measure-Object -Maximum).Maximum, 3) } else { $null }
            echoAvg = if ($peaks.Count) { [math]::Round(($peaks | Measure-Object -Average).Average, 3) } else { $null }
        }
        Post "/debug/preview-play" @{ play = $false } | Out-Null
        Start-Sleep -Seconds 1
    }
    return $rows
}

if ($null -eq (Get_ "/state")) { Write-Output "device/app unreachable"; exit 1 }

$all = @()
$all += RunArm $false 3
$all += RunArm $true 3
Write-Output "--- ablation summary ---"
$all | Format-Table -AutoSize | Out-String -Width 140
