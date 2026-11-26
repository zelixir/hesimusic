param(
    [string]$Base = "http://127.0.0.1:18765",
    [long]$SongId = 41017,
    [int[]]$Candidates = @(1, 3),
    [int]$Samples = 4,
    [int]$SampleIntervalSec = 2
)
$ErrorActionPreference = "Stop"

function PostJson([string]$Path, $Body) {
    $json = if ($null -eq $Body) { "{}" } else { ($Body | ConvertTo-Json -Compress) }
    return Invoke-RestMethod -Method Post -Uri ($Base + $Path) -ContentType "application/json" -Body ($json) -TimeoutSec 30
}
function GetJson([string]$Path) {
    return Invoke-RestMethod -Uri ($Base + $Path) -TimeoutSec 30
}
function WaitUntil([scriptblock]$Condition, [string]$What, [int]$TimeoutSec = 15) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        try { if (& $Condition) { return } } catch { }
        Start-Sleep -Milliseconds 300
    }
    throw "timeout waiting for $What"
}

Write-Output "== reconnect =="
PostJson "/debug/reconnect" $null | Out-Null
Write-Output "== navigate loop/$SongId =="
PostJson "/navigate" @{ route = "loop/$SongId" } | Out-Null
WaitUntil { (GetJson "/debug/ui").candidatesCount -gt 0 } "candidate list" 90
$ui0 = GetJson "/debug/ui"
Write-Output ("ui route=" + $ui0.route + " candidates=" + $ui0.candidatesCount + " selected=" + $ui0.selectedIndex)

$all = @()
foreach ($cand in $Candidates) {
    Write-Output ("=== candidate #" + $cand + " ===")
    WaitUntil { (GetJson "/debug/ui").candidatesCount -ge $cand } "candidate list ready" 60
    $picked = PostJson "/debug/candidate" @{ index = $cand }
    if (-not $picked.ok) { throw "candidate $cand not selected" }
    if ([int]$picked.selectedIndex -ne $cand) { throw "selectedIndex mismatch: $($picked.selectedIndex)" }
    $ui = GetJson "/debug/ui"
    if ([int]$ui.selectedIndex -ne $cand) { throw "ui selectedIndex mismatch: $($ui.selectedIndex)" }
    Write-Output ("  picked A=" + $picked.aMs + " B=" + $picked.bMs + " mode=" + $ui.mode)

    PostJson "/debug/seam" @{ enable = $true; route = $true } | Out-Null
    PostJson "/debug/mode" @{ mode = "SEAM" } | Out-Null
    WaitUntil {
        $u = GetJson "/debug/ui"
        $u.mode -eq "SEAM" -and $u.prepared
    } "mode SEAM prepared"
    Write-Output "  mode=SEAM prepared=true"
    # 注意:/state.loop 描述的是**主播放**的 loop 路径,预览起播后它仍然是 none。
    # 预览是否真的在跑,只能看 /debug/preview 的 isPlaying 与位置推进。
    $modeState = GetJson "/state"
    Write-Output ("  mode state: mainLoopPath=" + $modeState.loop.loopPath +
        " engine=" + $modeState.loop.engine)

    $play = PostJson "/debug/preview-play" @{ play = $true }
    if (-not $play.ok) { throw "preview-play failed" }
    WaitUntil {
        $p = GetJson "/debug/preview"
        [bool]$p.snapshot.isPlaying
    } "preview isPlaying" 20
    $p0 = GetJson "/debug/preview"
    if ([string]::IsNullOrEmpty($p0.snapshot.error)) { $errText = "none" } else { $errText = $p0.snapshot.error }
    Write-Output ("  playing=true pos=" + $p0.snapshot.displayMs + " engine=" + $p0.snapshot.engine +
        " mode=" + $p0.snapshot.mode + " err=" + $errText)

    $prevFrames = -1
    $prevAt = Get-Date
    for ($k = 0; $k -lt $Samples; $k++) {
        Start-Sleep -Seconds $SampleIntervalSec
        $p = GetJson "/debug/preview"
        if (-not [bool]$p.snapshot.isPlaying) { throw "preview stopped before sample $k" }
        $s = GetJson "/state"
        $e = $s.pcmEcho
        $ref = $s.pcmRefEcho
        $frames = [long]$e.frames
        $nowAt = Get-Date
        if ($prevFrames -ge 0) {
            $dt = ($nowAt - $prevAt).TotalSeconds
            $need = 44100 * $dt * 0.5
            if (($frames - $prevFrames) -lt $need) {
                throw "pcmEcho not fed: deltaFrames=$($frames - $prevFrames) need>$([math]::Round($need))"
            }
        }
        $prevFrames = $frames
        $prevAt = $nowAt
        $corrText = "-"; $rmsText = "-"; $maxText = "-"; $ratioText = "-"; $firstText = "-"; $mapText = "-"
        if ($ref -and $ref.ready) {
            $corrText = [math]::Round([double]$ref.corr, 4)
            $rmsText = [math]::Round([double]$ref.rmsDiffDb, 1)
            $maxText = [math]::Round([double]$ref.maxDiff, 4)
            $ratioText = [math]::Round([double]$ref.ratio, 3)
            $firstText = [math]::Round([double]$ref.firstDiffMs, 1)
            $mapText = [string]$ref.mapUsed
            $refReadyText = [string]$ref.ready
            $refErrText = [string]$ref.error
            $refGapText = [string]$ref.gapResets
            $refJumpText = [string]$ref.loopJump
            $refPartText = [string]$ref.partialWrites
        }
        $line = "  t" + (($k + 1) * $SampleIntervalSec) + "s playing=true pos=" + $p.snapshot.displayMs +
            " peak=" + [math]::Round([double]$e.peak, 3) +
            " lag=" + $e.lagMs + " ratio=" + [math]::Round([double]$e.ratio, 2) +
            " hold=" + $e.holdMs + " corr1s=" + [math]::Round([double]$e.corr1s, 2) +
            " fed=" + $e.frames + "/age=" + $e.fedAgeMs +
            " corr=" + $corrText + " rmsDiff=" + $rmsText + "dBFS" +
            " maxDiff=" + $maxText + " ratio=" + $ratioText +
            " firstDiffMs=" + $firstText + " map=" + $mapText +
            " refReady=" + $refReadyText + " err=" + $refErrText +
            " gapResets=" + $refGapText + " loopJump=" + $refJumpText +
            " partialWrites=" + $refPartText
        if ($s.audioTrack) { $line += " atk=" + $s.audioTrack.alive + "/" + $s.audioTrack.maxConcurrent }
        Write-Output $line
        $all += [pscustomobject]@{
            cand = $cand
            tSec = ($k + 1) * $SampleIntervalSec
            isPlaying = [bool]$p.snapshot.isPlaying
            posMs = $p.snapshot.displayMs
            peak = [math]::Round([double]$e.peak, 3)
            lagMs = $e.lagMs
            ratio = [math]::Round([double]$e.ratio, 2)
            holdMs = $e.holdMs
            corr1s = [math]::Round([double]$e.corr1s, 2)
            corr = if ($ref -and $ref.ready) { [math]::Round([double]$ref.corr, 4) } else { $null }
            rmsDiffDb = if ($ref -and $ref.ready) { [math]::Round([double]$ref.rmsDiffDb, 1) } else { $null }
            energyRatio = if ($ref -and $ref.ready) { [math]::Round([double]$ref.ratio, 3) } else { $null }
            firstDiffMs = if ($ref -and $ref.ready) { [math]::Round([double]$ref.firstDiffMs, 1) } else { $null }
            mapUsed = if ($ref -and $ref.ready) { [string]$ref.mapUsed } else { $null }
        }
    }
    PostJson "/debug/preview-play" @{ play = $false } | Out-Null
    Start-Sleep -Seconds 1
}

Write-Output "--- summary (all rows have isPlaying=true) ---"
$all | Format-Table -AutoSize | Out-String -Width 160
# --- 方向锁定保护(issue 00035 事故):记录进入时的旋转设置,结束时若被改动则恢复 ---
$rotSerial = $env:ROTATION_GUARD_SERIAL
if (-not $rotSerial) { $rotSerial = "e95221d0" }
$rotAdb = "$env:ANDROID_HOME\platform-tools\adb.exe"
$rotBefore = (& $rotAdb -s $rotSerial shell "settings get system accelerometer_rotation" 2>$null)
if ($rotBefore) { $rotBefore = $rotBefore.Trim() }
$rotUserBefore = (& $rotAdb -s $rotSerial shell "settings get system user_rotation" 2>$null)
if ($rotUserBefore) { $rotUserBefore = $rotUserBefore.Trim() }
function RestoreRotationGuard {
    if (-not $rotBefore) { return }
    $now = (& $rotAdb -s $rotSerial shell "settings get system accelerometer_rotation" 2>$null)
    if ($now) { $now = $now.Trim() }
    if ($now -ne $rotBefore) {
        & $rotAdb -s $rotSerial shell ("settings put system accelerometer_rotation " + $rotBefore) | Out-Null
        if ($rotUserBefore) { & $rotAdb -s $rotSerial shell ("settings put system user_rotation " + $rotUserBefore) | Out-Null }
        Write-Output ("[rotation-guard] CHANGED " + $rotBefore + " -> " + $now + "; restored")
    } else {
        Write-Output ("[rotation-guard] unchanged (" + $now + ")")
    }
}

# 脚本结束前调用:RestoreRotationGuard
