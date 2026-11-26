<#
  把媒体音量压到 0(只允许往下调,永不往上)。

  背景:测试机必须始终保持媒体音量为 0(用户硬性要求)。
  这台 ROM 没有 `media` 命令,`cmd media_session volume --set` 也不生效,
  所以用 STREAM_MUSIC 的 streamVolume 读数 + 按 VOLUME_DOWN 键次数来落地。

  用法:
    pwsh -File tools/ensure-silent.ps1 [-Serial <adb serial>]
  退出码:0 = 已确认 0;1 = 仍不为 0(附读数)
#>
param([string]$Serial = "")

$ErrorActionPreference = "Stop"
$adb = Join-Path $env:ANDROID_HOME "platform-tools\adb.exe"
$target = @()
if ($Serial -ne "") { $target = @("-s", $Serial) }

function GetMusicVolume {
    $out = & $adb @target shell dumpsys audio 2>$null
    $i = ($out | Select-String -Pattern "STREAM_MUSIC" | Select-Object -First 1).LineNumber
    if (-not $i) { return $null }
    $block = $out | Select-Object -Skip ($i - 1) -First 12
    $line = $block | Select-String -Pattern "streamVolume:(\d+)" | Select-Object -First 1
    if (-not $line) { return $null }
    return [int]$line.Matches[0].Groups[1].Value
}

$vol = GetMusicVolume
if ($null -eq $vol) { Write-Host "读不到 STREAM_MUSIC 音量"; exit 1 }

$guard = 0
while ($vol -gt 0 -and $guard -lt 40) {
    & $adb @target shell input keyevent 25 | Out-Null   # KEYCODE_VOLUME_DOWN
    Start-Sleep -Milliseconds 150
    $vol = GetMusicVolume
    $guard++
}

if ($vol -eq 0) { Write-Host "媒体音量=0(已确认)"; exit 0 }
Write-Host ("媒体音量仍为 " + $vol)
exit 1