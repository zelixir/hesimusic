<#
  00035 一键取证:接缝检查是否出现"第二路音频"或"同一段延迟副本"。

  用法:
    pwsh -NoProfile -File tools/verify-00035.ps1 -Serial e95221d0 [-SongId 41017] [-Seconds 20]

  做四件事:
    1. 打开该歌结果页,点播放(接缝检查模式)
    2. 只对预览开 tap(/debug/tap {main:false})
    3. 每 300ms 轮询 /debug/sinks,统计 audibleCount 与每个 sink 的 owner/fps/tapBytes
    4. 拉 PCM 跑 e2e-artifacts/dupcheck.ts 做 50~300ms 互相关

  判据:
    audibleCount=2 且两个 owner 都 >0  -> 双路(主播放+预览)
    PCM 在 50~300ms 出现 |corr|>0.7    -> 单轨内容重复
    两者都没有                        -> 本次未复现(要记录操作顺序再试)
#>
param(
  [Parameter(Mandatory = $true)][string]$Serial,
  [int]$SongId = 41017,
  [int]$Seconds = 20,
  [string]$OutDir = "e2e-artifacts/00035-run"
)

$ErrorActionPreference = "Stop"
$adb = Join-Path $env:ANDROID_HOME "platform-tools\adb.exe"
$base = "http://127.0.0.1:18765"
New-Item -ItemType Directory -Force $OutDir | Out-Null

function A { param([string[]]$argv) & $adb -s $Serial @argv }

Write-Host "== device $Serial"
& $adb -s $Serial shell getprop ro.product.model
& $adb -s $Serial shell dumpsys package com.zjr.hesimusic.v2 2>$null | Select-String "versionName" | Select-Object -First 1
& $adb -s $Serial shell dumpsys package com.zjr.hesimusic 2>$null | Select-String "versionName" | Select-Object -First 1

$pkg = if ((& $adb -s $Serial shell pm list packages | Select-String "com.zjr.hesimusic.v2")) { "com.zjr.hesimusic.v2" } else { "com.zjr.hesimusic" }
Write-Host "== package $pkg"

& $adb -s $Serial forward --remove-all 2>$null | Out-Null
& $adb -s $Serial forward tcp:18765 tcp:8765 | Out-Null
& $adb -s $Serial shell am force-stop $pkg
& $adb -s $Serial shell monkey -p $pkg -c android.intent.category.LAUNCHER 1 2>&1 | Out-Null
Start-Sleep -Seconds 12

try { Invoke-RestMethod -Method Post -Uri "$base/navigate" -ContentType "application/json" -Body ([Text.Encoding]::UTF8.GetBytes((@{ route = "loop/$SongId" } | ConvertTo-Json -Compress))) -TimeoutSec 20 | Out-Null } catch { Write-Host "navigate failed: $($_.Exception.Message)" }
Start-Sleep -Seconds 4

& $adb -s $Serial shell uiautomator dump /sdcard/verify00035.xml | Out-Null
& $adb -s $Serial pull /sdcard/verify00035.xml "$OutDir/ui.xml" 2>&1 | Out-Null
$ui = Get-Content "$OutDir/ui.xml" -Raw
$m = [regex]::Match($ui, 'content-desc="播放"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
if ($m.Success) {
  $cx = [int](([int]$m.Groups[1].Value + [int]$m.Groups[3].Value) / 2)
  $cy = [int](([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2)
  & $adb -s $Serial shell input tap $cx $cy
  Write-Host "== tapped play at $cx,$cy"
} else {
  Write-Host "== play button not found, continuing anyway"
}

try { Invoke-RestMethod -Method Post -Uri "$base/debug/tap" -ContentType "application/json" -Body ([Text.Encoding]::UTF8.GetBytes((@{ path = "evidence/verify00035.wav"; main = $false } | ConvertTo-Json -Compress))) -TimeoutSec 15 | ConvertTo-Json -Compress } catch { Write-Host "tap failed: $($_.Exception.Message)" }

$rows = @()
$t0 = Get-Date
for ($i = 0; $i -lt [Math]::Ceiling($Seconds * 1000 / 300); $i++) {
  $ms = [int]((Get-Date) - $t0).TotalMilliseconds
  try {
    $s = Invoke-RestMethod -Uri "$base/debug/sinks" -TimeoutSec 5
    $parts = @($s.sinkStats | ForEach-Object { "{0}:{1}:{2}:{3}" -f $_.owner, $_.id, [int]$_.framesPerSec, $_.tapBytes })
    $rows += ("{0} audible={1} {2}" -f $ms, $s.audibleCount, ($parts -join " "))
  } catch { $rows += ("{0} err" -f $ms) }
  Start-Sleep -Milliseconds 300
}
$rows | Set-Content "$OutDir/sinks.txt" -Encoding utf8

$maxAudible = ($rows | ForEach-Object { if ($_ -match "audible=(\d+)") { [int]$Matches[1] } } | Measure-Object -Maximum).Maximum
Write-Host "== max audibleCount = $maxAudible"
$rows | Select-Object -First 3
$rows | Select-Object -Last 3

try {
  & $adb -s $Serial exec-out run-as $pkg cat files/evidence/verify00035.wav > "$OutDir/pcm.wav"
  $len = (Get-Item "$OutDir/pcm.wav").Length
  Write-Host "== pcm bytes = $len"
  if ($len -gt 100000) {
    & bun run e2e-artifacts/dupcheck.ts "$OutDir/pcm.wav"
  }
} catch { Write-Host "pcm pull failed: $($_.Exception.Message)" }

& $adb -s $Serial forward --remove-all 2>$null | Out-Null
Write-Host "== done, evidence in $OutDir"