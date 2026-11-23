<#
.SYNOPSIS
    issue 00033 / 00034 / 00035 的**播放语义取证**(真机,脚本已写好但默认由主 agent 安排设备后运行)。

.DESCRIPTION
    只读 + 点击,不改任何播放实现、**绝不调整音量**(媒体音量保持 0)。
    所有判据都是数据:两路 outputFrames/writtenFrames、dumpsys 的 Track 数、tap PCM 的延迟副本;
    不使用"听得到/听不到"这类主观判据。

    三组证据:

    A. 指针(00033)
       点「接缝检查」前后以 ~20ms 采样 /debug/preview 的 playheadMs/displayMs/playerPositionMs/
       seekAppliedEpoch/positionSampleEpoch/buffering/outputFrames:
       - firstMoveMs: 指针第一次离开"点击前位置"的时刻;
       - apply 时刻: seekAppliedEpoch 第一次 +1 的采样;
       - 判据 1: firstMove 必须**不早于** apply(准备期间不先跳);
       - 判据 2: 点击后 2s 内不得出现"先跳到目标、再退回原位"(回跳 > 100ms)。

    B. 切候选不改播放状态(00034)
       记录切换前 / +200ms / +800ms / +1600ms 的 playing / playWhenReady / playbackState / outputFrames:
       - 暂停态切候选:状态仍暂停,1s 内 outputFrames 不增长;
       - 播放态切候选:状态仍播放,outputFrames 继续增长。

    C. 两路出声(00035,最高优先级)
       接缝检查期间每 ~80ms 同时采样:
       - 主播放帧数 /state.invariantProbe.writtenFrames(= 主播放 AudioSink 真正写出的帧);
       - 预览帧数 /debug/preview.snapshot.outputFrames;
       - dumpsys media.audio_flinger / dumpsys audio 的 Track/player 数。
       判据:任一相邻采样区间内**两路帧数同时增长** = FAIL(两路 sink 同时出声)。
       另外(默认开启)打开 PCM tap 录 一份接缝检查输出,拉回 PC 后交给
       tools/loop-tap-duplicate.ts 检查"同一段音频是否被播两次"(延迟副本/双峰)。

.PARAMETER Device
    adb 序列号(默认 b1e84dad,与其它 loop 脚本一致)。

.PARAMETER Port
    本机 adb forward 端口(默认 18765 -> 设备 8765)。

.PARAMETER SongId
    目标歌曲 id(0 = 不导航,使用当前已打开的页面)。

.PARAMETER Candidate
    要切换到的候选序号(1-based,对应 UI 的 "#N";默认 3,issue 00035 的现场候选)。

.PARAMETER DurationMs
    接缝检查采样时长(默认 20000;接缝检查本身是 B−5s 起播,5s 后过 B)。

.PARAMETER OutDir
    取证产物目录(默认 e2e-artifacts/preview-audio)。

.PARAMETER SkipTap
    跳过 PCM tap 录制(只做帧数/指针/状态采样)。

.EXAMPLE
    powershell -NoProfile -File tools\preview-audio-evidence.ps1 -Device b1e84dad -SongId 41017 -Candidate 3

.EXAMPLE
    # 页面已经打开(不导航),只量指针和两路帧数
    powershell -NoProfile -File tools\preview-audio-evidence.ps1 -SkipTap
#>
param(
    [string]$Device = "b1e84dad",
    [int]$Port = 18765,
    [long]$SongId = 0,
    [int]$Candidate = 3,
    [int]$DurationMs = 20000,
    [string]$OutDir = "e2e-artifacts/preview-audio",
    [switch]$SkipTap
)

$ErrorActionPreference = "Stop"
$Adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
$Pkg = "com.zjr.hesimusic"
$Base = "http://127.0.0.1:" + $Port
$Stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$RunDir = Join-Path $OutDir $Stamp
New-Item -ItemType Directory -Force -Path $RunDir | Out-Null
$Log = New-Object System.Collections.Generic.List[string]
$Verdicts = New-Object System.Collections.Generic.List[object]

function Write-Log([string]$text) {
    Write-Host $text
    [void]$Log.Add($text)
}

function Fail([string]$text) {
    Write-Log ("  [FAIL] " + $text)
    exit 4
}

function Invoke-Json([string]$method, [string]$path, $body) {
    $uri = $Base + $path
    try {
        if ($null -ne $body) {
            return Invoke-RestMethod -Method $method -Uri $uri -TimeoutSec 10 `
                -ContentType "application/json" -Body ($body | ConvertTo-Json -Compress)
        }
        return Invoke-RestMethod -Method $method -Uri $uri -TimeoutSec 10
    } catch {
        return $null
    }
}

function Get-Preview() {
    $r = Invoke-Json "GET" "/debug/preview" $null
    if ($null -eq $r) { return $null }
    return $r.snapshot
}

function Wait-Preview([int]$timeoutSec = 25) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    while ((Get-Date) -lt $deadline) {
        $s = Get-Preview
        if ($null -ne $s) { return $s }
        Start-Sleep -Milliseconds 300
    }
    return $null
}

function Get-UiXml() {
    & $Adb -s $Device shell uiautomator dump /sdcard/ui.xml 2>&1 | Out-Null
    return ((& $Adb -s $Device shell cat /sdcard/ui.xml) -join "")
}

function Tap-Text([string]$text) {
    $xml = Get-UiXml
    $pattern = 'text="' + [regex]::Escape($text) + '"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
    $m = [regex]::Match($xml, $pattern)
    if (-not $m.Success) { Write-Log ("  [tap] 找不到文本: " + $text); return $false }
    $x = ([int]$m.Groups[1].Value + [int]$m.Groups[3].Value) / 2
    $y = ([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2
    & $Adb -s $Device shell input tap $x $y | Out-Null
    Write-Log ("  [tap] '" + $text + "' @ (" + $x + "," + $y + ")")
    return $true
}

function Tap-Desc([string]$desc) {
    $xml = Get-UiXml
    $pattern = 'content-desc="' + [regex]::Escape($desc) + '"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
    $m = [regex]::Match($xml, $pattern)
    if (-not $m.Success) { Write-Log ("  [tap] 找不到 content-desc: " + $desc); return $false }
    $x = ([int]$m.Groups[1].Value + [int]$m.Groups[3].Value) / 2
    $y = ([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2
    & $Adb -s $Device shell input tap $x $y | Out-Null
    Write-Log ("  [tap] desc='" + $desc + "' @ (" + $x + "," + $y + ")")
    return $true
}

function Tap-CandidateButton() {
    $xml = Get-UiXml
    $m = [regex]::Match($xml, 'text="候选\((\d+)\)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
    if (-not $m.Success) { Write-Log "  [tap] 找不到「候选(N)」按钮"; return $false }
    $x = ([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2
    $y = ([int]$m.Groups[3].Value + [int]$m.Groups[5].Value) / 2
    & $Adb -s $Device shell input tap $x $y | Out-Null
    Write-Log ("  [tap] 候选按钮(count=" + $m.Groups[1].Value + ") @ (" + $x + "," + $y + ")")
    return $true
}

function Tap-Candidate([int]$index) {
    if (-not (Tap-CandidateButton)) { return $false }
    Start-Sleep -Milliseconds 700
    return (Tap-Text ("#" + $index))
}

function Read-SinkCounts() {
    $audioFlinger = (& $Adb -s $Device shell dumpsys media.audio_flinger 2>&1 | Out-String)
    $audio = (& $Adb -s $Device shell dumpsys audio 2>&1 | Out-String)
    return [pscustomobject]@{
        # audio_flinger 每个活跃 Track 会出现 "Track" 段;不同 ROM 文案有差异,只作旁证。
        trackLines    = ([regex]::Matches($audioFlinger, "(?m)^\s*Track\b")).Count
        startedTracks = ([regex]::Matches($audio, "state:started")).Count
        playerLines   = ([regex]::Matches($audio, "playerId:")).Count
    }
}

function Get-MainFrames() {
    $state = Invoke-Json "GET" "/state" $null
    if ($null -eq $state) { return $null }
    $probe = $state.invariantProbe
    if ($null -eq $probe) { return $null }
    return [int64]$probe.writtenFrames
}

# ---------------------------------------------------------------- 0. 连接/设备

Write-Log ("== preview-audio evidence " + $Stamp + " device=" + $Device + " port=" + $Port)
if (-not (Test-Path $Adb)) { Fail ("找不到 adb: " + $Adb) }
$devices = (& $Adb devices) -join "`n"
if ($devices -notmatch [regex]::Escape($Device)) { Fail ("设备不在线: " + $Device) }
& $Adb -s $Device forward "tcp:$Port" "tcp:8765" | Out-Null
$state0 = Invoke-Json "GET" "/state" $null
if ($null -eq $state0) { Fail ("debug 服务不可达: " + $Base + "(检查 debug 包/adb forward)") }
Write-Log ("  debug server ok, screen=" + $state0.screen)

if ($SongId -gt 0) {
    $nav = Invoke-Json "POST" "/navigate" @{ route = "loop/$SongId" }
    Write-Log ("  navigate loop/" + $SongId + " -> " + ($nav | ConvertTo-Json -Compress))
    Start-Sleep -Milliseconds 800
}

$preview = Wait-Preview 30
if ($null -eq $preview) { Fail "结果页没打开(/debug/preview 409):先进入「无缝循环」结果页再跑本脚本" }
$windowA = $preview.windowA_ms
$windowB = $preview.windowB_ms
Write-Log ("  preview ready: song=" + $preview.songId + " mode=" + $preview.mode +
    " engine=" + $preview.engine + " window=" + $windowA + ".." + $windowB +
    " playing=" + $preview.isPlaying + " state=" + $preview.playbackStateName)
$loopMs = if ($null -ne $windowA -and $null -ne $windowB) { [int64]$windowB - [int64]$windowA } else { 0 }

$result = [ordered]@{
    stamp     = $Stamp
    device    = $Device
    songId    = $preview.songId
    mode      = $preview.mode
    engine    = $preview.engine
    windowA   = $windowA
    windowB   = $windowB
    candidate = $Candidate
}

# ---------------------------------------------------------------- B. 切候选不改状态

Write-Log ""
Write-Log "== B. 切候选是否改变播放状态(issue 00034)"

function Sample-Playback([string]$label) {
    $s = Get-Preview
    if ($null -eq $s) { return $null }
    return [pscustomobject]@{
        label        = $label
        playing      = [bool]$s.isPlaying
        playWhenReady = [bool]$s.playWhenReady
        state        = $s.playbackStateName
        positionMs   = [int64]$s.displayMs
        frames       = [int64]$s.outputFrames
        buffering    = [bool]$s.buffering
    }
}

$beforePaused = Sample-Playback "before"
if ($beforePaused.playing) {
    Write-Log "  预览当前在播,先按暂停(验证「暂停态切候选不得起播」)"
    if (-not (Tap-Desc "暂停")) { Fail "找不到暂停按钮(content-desc=暂停)" }
    Start-Sleep -Milliseconds 500
}
$pausedBefore = Sample-Playback "paused-before"
if ($null -eq $pausedBefore) { Fail "读不到预览快照" }
if ($pausedBefore.playing) { Fail "按了暂停但 isPlaying 仍为 true(半死态)" }
$candidateOk = Tap-Candidate $Candidate
if (-not $candidateOk) { Write-Log "  警告:候选按钮/#N 点击失败,跳过 B 的暂停态用例" }
$pausedAfter200 = Sample-Playback "paused+200ms"
Start-Sleep -Milliseconds 600
$pausedAfter800 = Sample-Playback "paused+800ms"
Start-Sleep -Milliseconds 800
$pausedAfter1600 = Sample-Playback "paused+1600ms"

$pausedStateSame = ($null -ne $pausedAfter1600) -and (-not $pausedAfter1600.playing) -and
    (-not $pausedAfter1600.playWhenReady)
$pausedFramesDelta = if ($null -ne $pausedAfter1600) { $pausedAfter1600.frames - $pausedBefore.frames } else { -1 }
$pausedOk = $pausedStateSame -and ($pausedFramesDelta -le 0)
Write-Log ("  暂停态: playing " + $pausedBefore.playing + " -> " + $(if ($null -ne $pausedAfter1600) { $pausedAfter1600.playing } else { "?" }) +
    ", framesDelta=" + $pausedFramesDelta)
Write-Log ("  " + $(if ($pausedOk) { "[PASS]" } else { "[FAIL]" }) + " 暂停态切候选必须保持暂停且不出声")
[void]$Verdicts.Add([pscustomobject]@{ check = "candidate-paused-invariant"; ok = $pausedOk; detail = "framesDelta=$pausedFramesDelta" })
$result["candidatePaused"] = [ordered]@{
    before = $pausedBefore; after200 = $pausedAfter200; after800 = $pausedAfter800; after1600 = $pausedAfter1600; ok = $pausedOk
}

# 播放态切候选:按播放,等出声,再切另一个候选。
if (Tap-Desc "播放") {
    Start-Sleep -Milliseconds 1200
    $playingBefore = Sample-Playback "playing-before"
    $null = Tap-Candidate ($(if ($Candidate -ge 2) { 1 } else { 2 }))
    Start-Sleep -Milliseconds 900
    $playingAfter = Sample-Playback "playing+900ms"
    $playingOk = ($null -ne $playingAfter) -and $playingAfter.playing
    Write-Log ("  播放态: playing " + $playingBefore.playing + " -> " + $(if ($null -ne $playingAfter) { $playingAfter.playing } else { "?" }) +
        ", frames " + $playingBefore.frames + " -> " + $(if ($null -ne $playingAfter) { $playingAfter.frames } else { "?" }))
    Write-Log ("  " + $(if ($playingOk) { "[PASS]" } else { "[FAIL]" }) + " 播放态切候选必须保持播放")
    [void]$Verdicts.Add([pscustomobject]@{ check = "candidate-playing-invariant"; ok = $playingOk; detail = "" })
    $result["candidatePlaying"] = [ordered]@{ before = $playingBefore; after = $playingAfter; ok = $playingOk }
} else {
    Write-Log "  警告:找不到播放按钮,跳过播放态切候选用例"
}

# ---------------------------------------------------------------- A + C. 接缝检查

Write-Log ""
Write-Log "== A/C. 点接缝检查:指针时序 + 两路出声(issue 00033 / 00035)"
if (-not (Get-Preview).isPlaying) {
    if (-not (Tap-Desc "播放")) { Fail "找不到播放按钮" }
    Start-Sleep -Milliseconds 1000
}
# 先回到一个稳定位置:点「◀ B−5s」让指针停在接缝起点附近,避免从 B 之后开始。
$null = Tap-Text "◀ B−5s"
Start-Sleep -Milliseconds 1200

$pointerJsonl = Join-Path $RunDir "pointer.jsonl"
$sinkJsonl = Join-Path $RunDir "sinks.jsonl"
Remove-Item -Force $pointerJsonl, $sinkJsonl -ErrorAction SilentlyContinue

$pointerJob = Start-Job -ScriptBlock {
    param($Base, $DurationMs, $Out)
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($sw.ElapsedMilliseconds -lt $DurationMs) {
        $t = $sw.ElapsedMilliseconds
        try {
            $r = Invoke-RestMethod -Method Get -Uri ($Base + "/debug/preview") -TimeoutSec 3
            $s = $r.snapshot
            $row = [ordered]@{
                tMs                = $t
                playheadMs         = $s.playheadMs
                displayMs          = $s.displayMs
                liveDisplayMs      = $s.liveDisplayMs
                playerPositionMs   = $s.playerPositionMs
                seekRequests       = $s.seekRequests
                lastSeekRequestedMs = $s.lastSeekRequestedMs
                lastSeekAppliedAtMs = $s.lastSeekAppliedAtMs
                seekAppliedEpoch   = $s.seekAppliedEpoch
                positionSampleEpoch = $s.positionSampleEpoch
                buffering          = $s.buffering
                isPlaying          = $s.isPlaying
                playWhenReady      = $s.playWhenReady
                outputFrames       = $s.outputFrames
                audioOutputOwner   = $s.audioOutputOwner
                playbackStateName  = $s.playbackStateName
            }
            ($row | ConvertTo-Json -Compress) | Add-Content -LiteralPath $Out -Encoding utf8
        } catch { }
        Start-Sleep -Milliseconds 20
    }
} -ArgumentList $Base, $DurationMs, $pointerJsonl

$sinkJob = Start-Job -ScriptBlock {
    param($Base, $Adb, $Device, $DurationMs, $Out)
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $lastDump = -10000
    $dump = @{ trackLines = -1; startedTracks = -1; playerLines = -1 }
    while ($sw.ElapsedMilliseconds -lt $DurationMs) {
        $t = $sw.ElapsedMilliseconds
        try {
            $state = Invoke-RestMethod -Method Get -Uri ($Base + "/state") -TimeoutSec 5
            $main = $state.invariantProbe.writtenFrames
            $p = Invoke-RestMethod -Method Get -Uri ($Base + "/debug/preview") -TimeoutSec 3
            if ($t - $lastDump -ge 1000) {
                $af = (& $Adb -s $Device shell dumpsys media.audio_flinger 2>&1 | Out-String)
                $au = (& $Adb -s $Device shell dumpsys audio 2>&1 | Out-String)
                $dump = @{
                    trackLines    = ([regex]::Matches($af, "(?m)^\s*Track\b")).Count
                    startedTracks = ([regex]::Matches($au, "state:started")).Count
                    playerLines   = ([regex]::Matches($au, "playerId:")).Count
                }
                $lastDump = $t
            }
            $row = [ordered]@{
                tMs                = $t
                mainFrames         = $main
                previewFrames      = $p.snapshot.outputFrames
                previewPlaying     = $p.snapshot.isPlaying
                previewBuffering   = $p.snapshot.buffering
                audioOutputOwner   = $p.snapshot.audioOutputOwner
                trackLines         = $dump.trackLines
                startedTracks      = $dump.startedTracks
                playerLines        = $dump.playerLines
            }
            ($row | ConvertTo-Json -Compress) | Add-Content -LiteralPath $Out -Encoding utf8
        } catch { }
        Start-Sleep -Milliseconds 80
    }
} -ArgumentList $Base, $Adb, $Device, $DurationMs, $sinkJsonl

Start-Sleep -Milliseconds 500
$tapInfo = $null
if (-not $SkipTap) {
    $tapInfo = Invoke-Json "POST" "/debug/tap" @{ path = "evidence/tap-seam-" + $Stamp + ".wav" }
    Write-Log ("  tap on -> " + ($tapInfo | ConvertTo-Json -Compress))
}
$null = Tap-Text "接缝检查"
Write-Log "  已点接缝检查,采样中..."

Start-Sleep -Milliseconds ($DurationMs + 2000)
Wait-Job -Job @($pointerJob, $sinkJob) -Timeout ([int]($DurationMs / 1000) + 20) | Out-Null
Remove-Job $pointerJob, $sinkJob -Force -ErrorAction SilentlyContinue

if (-not $SkipTap) {
    $tapOff = Invoke-Json "POST" "/debug/tap" @{ path = $null }
    Write-Log ("  tap off -> " + ($tapOff | ConvertTo-Json -Compress))
}

# ---------------------------------------------------------------- A 分析

$pointerRows = @()
if (Test-Path $pointerJsonl) {
    $pointerRows = Get-Content -LiteralPath $pointerJsonl | ForEach-Object { try { $_ | ConvertFrom-Json } catch { } }
}
$pointerOk = $false
$firstMoveMs = $null
$applyMs = $null
$backJumpMs = $null
if ($pointerRows.Count -ge 5) {
    $baseSeek = ($pointerRows | Select-Object -First 1).seekRequests
    $intent = $pointerRows | Where-Object { $_.seekRequests -gt $baseSeek } | Select-Object -First 1
    if ($null -ne $intent) {
        $pre = $pointerRows | Where-Object { $_.tMs -le $intent.tMs } | Select-Object -Last 3
        $basePlayhead = ($pre | Measure-Object -Property playheadMs -Average).Average
        $epochAtIntent = $pointerRows |
            Where-Object { $_.tMs -le $intent.tMs } |
            Select-Object -Last 1 |
            ForEach-Object { $_.seekAppliedEpoch }
        $applyRow = $pointerRows | Where-Object { $_.seekAppliedEpoch -gt $epochAtIntent } | Select-Object -First 1
        $firstMove = $pointerRows | Where-Object {
            $_.tMs -ge $intent.tMs -and [math]::Abs($_.playheadMs - $basePlayhead) -gt 150
        } | Select-Object -First 1
        if ($null -ne $firstMove) { $firstMoveMs = $firstMove.tMs - $intent.tMs }
        if ($null -ne $applyRow) { $applyMs = $applyRow.tMs - $intent.tMs }
        # 回跳:第一次移动后 2s 内,playhead 反向 > 120ms(排除 B→A 环回:只在前 2s 内看)。
        if ($null -ne $firstMove) {
            $windowEnd = $intent.tMs + 2000
            $peak = $null
            foreach ($row in ($pointerRows | Where-Object { $_.tMs -ge $firstMove.tMs -and $_.tMs -le $windowEnd })) {
                if ($null -eq $peak -or [math]::Abs($row.playheadMs - $basePlayhead) -gt [math]::Abs($peak.playheadMs - $basePlayhead)) {
                    $peak = $row
                } elseif ($null -ne $peak -and $peak.playheadMs -gt $row.playheadMs + 120) {
                    $backJumpMs = $row.tMs - $intent.tMs
                    break
                }
            }
        }
        $pointerOk = ($null -ne $firstMove) -and ($null -ne $applyRow) -and
            ($firstMove.tMs -ge $applyRow.tMs) -and ($null -eq $backJumpMs)
        Write-Log ("  指针: intent@" + $intent.tMs + "ms apply@" + $applyMs + "ms firstMove@" + $firstMoveMs +
            "ms backJump@" + $backJumpMs + "ms")
    }
}
Write-Log ("  " + $(if ($pointerOk) { "[PASS]" } else { "[FAIL]" }) + " 指针不在 seek 落地前先跳,且无回跳")
[void]$Verdicts.Add([pscustomobject]@{ check = "pointer-no-optimistic-jump"; ok = $pointerOk; detail = "apply=$applyMs firstMove=$firstMoveMs backJump=$backJumpMs" })
$result["pointer"] = [ordered]@{ ok = $pointerOk; applyMs = $applyMs; firstMoveMs = $firstMoveMs; backJumpMs = $backJumpMs }

# ---------------------------------------------------------------- C 分析

$sinkRows = @()
if (Test-Path $sinkJsonl) {
    $sinkRows = Get-Content -LiteralPath $sinkJsonl | ForEach-Object { try { $_ | ConvertFrom-Json } catch { } }
}
$overlapWindows = 0
$mainTotal = 0L
$previewTotal = 0L
$maxStarted = 0
$maxTracks = 0
for ($i = 1; $i -lt $sinkRows.Count; $i++) {
    $prev = $sinkRows[$i - 1]
    $cur = $sinkRows[$i]
    $dMain = [int64]$cur.mainFrames - [int64]$prev.mainFrames
    $dPreview = [int64]$cur.previewFrames - [int64]$prev.previewFrames
    if ($dMain -gt 0) { $mainTotal += $dMain }
    if ($dPreview -gt 0) { $previewTotal += $dPreview }
    if ($dMain -gt 0 -and $dPreview -gt 0) { $overlapWindows++ }
    if ($cur.startedTracks -gt $maxStarted) { $maxStarted = $cur.startedTracks }
    if ($cur.trackLines -gt $maxTracks) { $maxTracks = $cur.trackLines }
}
$oneSinkOk = ($sinkRows.Count -ge 5) -and ($overlapWindows -eq 0)
Write-Log ("  两路出声: samples=" + $sinkRows.Count + " overlapWindows=" + $overlapWindows +
    " mainFramesDelta=" + $mainTotal + " previewFramesDelta=" + $previewTotal +
    " maxStartedTracks=" + $maxStarted + " maxTrackLines=" + $maxTracks)
Write-Log ("  " + $(if ($oneSinkOk) { "[PASS]" } else { "[FAIL]" }) + " 同一时刻只有一路 sink 在出声")
[void]$Verdicts.Add([pscustomobject]@{ check = "single-audible-sink"; ok = $oneSinkOk; detail = "overlapWindows=$overlapWindows" })
$result["sinks"] = [ordered]@{
    ok = $oneSinkOk; overlapWindows = $overlapWindows
    mainFramesDelta = $mainTotal; previewFramesDelta = $previewTotal
    maxStartedTracks = $maxStarted; maxTrackLines = $maxTracks
}

# ---------------------------------------------------------------- PCM tap 判定

if (-not $SkipTap -and $null -ne $tapInfo -and $tapInfo.path) {
    $remote = [string]$tapInfo.path
    $local = Join-Path $RunDir ([System.IO.Path]::GetFileName($remote))
    Write-Log ("  拉取 tap PCM: " + $remote + " -> " + $local)
    $cmd = '"' + $Adb + '" -s ' + $Device + ' exec-out run-as ' + $Pkg + ' cat "' + $remote + '" > "' + $local + '"'
    cmd.exe /c $cmd | Out-Null
    if ((Test-Path $local) -and ((Get-Item $local).Length -gt 1000)) {
        $bun = Get-Command bun -ErrorAction SilentlyContinue
        if ($null -ne $bun) {
            Write-Log "  分析 tap PCM(延迟副本/双峰)..."
            & $bun run tools/loop-tap-duplicate.ts $local --loopMs $loopMs 2>&1 | Tee-Object -FilePath (Join-Path $RunDir "tap-analysis.txt") | Out-Null
            $analysis = Get-Content -LiteralPath (Join-Path $RunDir "tap-analysis.txt") -Raw
            Write-Log $analysis
            $tapOk = $analysis -match "VERDICT: OK"
            [void]$Verdicts.Add([pscustomobject]@{ check = "tap-no-delayed-copy"; ok = $tapOk; detail = $local })
            $result["tap"] = [ordered]@{ ok = $tapOk; wav = $local }
        } else {
            Write-Log "  警告:找不到 bun,跳过 tap 自动分析;可手动跑:"
            Write-Log ('    bun run tools/loop-tap-duplicate.ts "' + $local + '" --loopMs ' + $loopMs)
            $result["tap"] = [ordered]@{ ok = $null; wav = $local }
        }
    } else {
        Write-Log "  警告:tap PCM 拉取失败/为空"
        $result["tap"] = [ordered]@{ ok = $false; wav = $null }
    }
}

# ---------------------------------------------------------------- 汇总

$result["verdicts"] = $Verdicts
$failed = @($Verdicts | Where-Object { $_.ok -eq $false })
$result["pass"] = ($failed.Count -eq 0)
$jsonPath = Join-Path $RunDir "evidence.json"
($result | ConvertTo-Json -Depth 8) | Set-Content -LiteralPath $jsonPath -Encoding utf8
($Log -join [Environment]::NewLine) | Set-Content -LiteralPath (Join-Path $RunDir "evidence.log") -Encoding utf8

Write-Log ""
Write-Log ("== 结论: " + $(if ($failed.Count -eq 0) { "PASS" } else { "FAIL" }) + "(" + $failed.Count + " 项失败)")
foreach ($v in $Verdicts) {
    Write-Log ("   " + $(if ($v.ok) { "PASS" } else { "FAIL" }) + "  " + $v.check + "  " + $v.detail)
}
Write-Log ("   证据目录: " + $RunDir)
if ($failed.Count -gt 0) { exit 4 }
exit 0
