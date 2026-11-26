# 预览 PCM tap(SOURCE + M3′，issue 00035 取证)

## 为什么单独写一页

主播放器和预览页各自持有一个 **独立的** `LoopAudioController`：

- 主播放器的 tap 由 `POST /debug/tap` 直接设到 `LoopAudioController.setPcmTap`；
- 预览页的 SOURCE 路径（环带 `sourceKind=band` 或回退的原生源）用的是
  `SourceRenderersFactory` 里的 `TapAudioSink`，必须在**预览实例的 controller** 上开 tap，
  否则 `tapOut == null`，文件永远 0 字节（或只有 44 字节 WAV 头）。

旧实现里 `LoopPreviewDebugBridge.setTap` 只调用"已注册的回调"，而回调是
`ensurePlayer(SOURCE)` 时才注册的。于是：

- 先开 tap、后进入预览/后切到 SOURCE → 新源收不到 tap；
- 引擎切换重建 SOURCE → 新源同样收不到；
- 页面重建后 bridge 里可能还挂着旧实例的 controller → 文件写不出来。

现场（v2 2.6.38 / 1348，SEAM + SOURCE）就是这种时序：`/debug/tap` 返回成功，
但 `files/` 下没有 wav。

## 现在的行为

`POST /debug/tap {"path":"evidence/seam.wav"}`（相对路径落到 app 的 `filesDir`）会：

1. 设主播放器 tap；
2. `LoopPreviewDebugBridge.setTap(file)`：记住当前文件，并通知已注册的预览 sink；
3. `PreviewProbe.applyTap(file)`：**直接**把 tap 设到当前 `PreviewPlayer` 的 controller。

因此：

- 预览已在播 SOURCE：**立刻生效，不需要 seek / 重选候选 / 重建播放器**；
- 预览还没创建：先开着 tap 即可，下一次创建 SOURCE（切到「仅循环段」/「接缝检查」等）
  时 `registerTap` 会**自动补发**当前文件；
- **M3′（完整循环）也已支持**：`LoopAudioSink` 实现同一套 tap，三条写路径
  （input / source / replay）都在 `writeToDelegate` 内落盘；`main:false` 时只取预览；
- 引擎 M3′ ↔ SOURCE 切换：`release()` 只清回调，不清当前文件，新源会续上同一个 wav；
- 预览播放器真正释放（退页/重建失败回退）时，tap 只在 **release/排空完成之后**才关：
  旧 sink 排空期间的数据也会进 wav（否则"叠加"会被构造性地过滤掉）；释放完成后才停止写入。

关闭：`POST /debug/tap {"path":null}`。关闭会立即停掉当前 sink 的写入并回填 WAV 头。

## 响应与自检

`POST /debug/tap` 返回示例：

```json
{
  "tapping": true,
  "path": "/data/user/0/com.zjr.hesimusic.v2/files/evidence/seam.wav",
  "previewAttached": true,
  "previewTapActive": true,
  "previewTapFile": "/data/user/0/com.zjr.hesimusic.v2/files/evidence/seam.wav"
}
```

- `previewAttached`：当前是否有预览实例（页面已 prepare）；
- `previewTapActive`：预览 controller 的 tap 是否已打开（格式已 configure 时立即为 true）；
- `previewTapFile`：bridge 记住的当前文件（引擎重建后会续上）。

播放中可轮询 `GET /debug/preview`：

- `tapActive` 应为 true；
- `tapBytes` 应随播放增长；
- `tapFile` 应与请求路径一致。

注意：**只有 SOURCE 路径写 tap**（环带/回退源）；M3′ 的 `LoopAudioSink` 不走 tap。
要取接缝 PCM，请确认 `/debug/preview.engine == "SOURCE"`。

## 取证命令

```powershell
# 开 tap
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18765/debug/tap `
  -ContentType application/json -Body '{"path":"evidence/seam.wav"}'
# 播放（或已有播放）2~6s，跨 B→A
# 关 tap
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18765/debug/tap `
  -ContentType application/json -Body '{"path":null}'
# 拉文件（v2 包名替换成 com.zjr.hesimusic 即主包）
adb -s <serial> exec-out run-as com.zjr.hesimusic.v2 `
  cat /data/user/0/com.zjr.hesimusic.v2/files/evidence/seam.wav > seam.wav
# 50~300ms 互相关
bun run tools/loop-tap-duplicate.ts seam.wav --minLagMs 50 --maxLagMs 300
```

判定：`suspicious=0 / strong=0` = 没有 50~300ms 的延迟副本；有次峰则说明内容被重复
（环带/回退内部），需要继续查"两路"还是"单路重复"。

## 为什么 2.6.41 上 sink 已注册但 tapBytes=0

/debug/tap 原来设置的是 PreviewProbe 指向的 PreviewPlayer 的 controller；如果 Probe 指向旧实例，
真正出声的 TapAudioSink 属于另一个 controller，就会出现：

- /debug/sinks.activeAudioSinks=1（sink 已登记）；
- 但该 sink 的 controller 没开 tap → tapBytes=0。

现在 /debug/tap 会遍历 **AudioSinkRegistry 里所有 sink**，直接对每个 sink 自己的 controller
调 setPcmTap，并记住当前文件给之后创建的 sink；响应新增
sinkTapTargets / sinkTapActive。/debug/preview.tapActive/tapBytes 只是当前实例的口径，
以 /debug/sinks.sinkStats[*].tapActive/tapBytes 为准。

## M3′ tap 的落盘口径

- `LoopAudioSink` 的 tap 与 `TapAudioSink` 共用 `LoopAudioController.setPcmTap`：
  WAV 头 + 44.1k/2ch（以实际 configure 的格式为准）；
- `writeToDelegate(buffer, pts, source)` 统一处理 input/source/replay，
  被闸门阻断时不写 tap；
- 单测覆盖：tap 开启三条路径都增长、tap 关闭不再增长、WAV 头为 RIFF/WAVE 且
  channels=2 / sampleRate=44100。

## 效果链之后抓音(debug only)

sink 的 tap 是 **pre-effects**;系统 MiSound/空间音频等 effect 在 sink 之后,可能加延迟副本。
debug 包提供:

    POST /debug/capture {"action":"start"}   # 或 /debug/capture/start
    POST /debug/capture {"action":"stop"}

- 第一次 start 会拉起 `CapturePermissionActivity`,依次请求 RECORD_AUDIO 和一次
  MediaProjection 系统授权,然后返回 **403** + 说明;授权后重试即开始;
- 抓取配置:`AudioPlaybackCaptureConfiguration` matching uid=self + USAGE_MEDIA,
  48kHz/2ch/PCM16;
- 文件:`files/evidence/mix.pcm`(裸 PCM)与 `files/evidence/mix.wav`(stop 时加 WAV 头);
- 状态:`/state.audioCapture`(running/frames/hasProjection/lastError/pcmPath/wavPath);
- MediaProjection 需要 `mediaProjection` 前台服务(debug 内 `CaptureForegroundService`),
  只在 debug 变体注册,release/prod 不受影响;
- 判据:tap(pre)与 capture(post)同时录 15s,对齐后做每-lag 平均相关;
  capture 在 50~300ms 出现 mean≈0.4~0.6 峰而 tap 没有 → 系统音效确认。

## 双路判定（不依赖 dumpsys）

GET /debug/sinks 的 sinkStats 每个 sink 给出：

- frames：累计写出帧数（单调递增）；
- framesPerSec：两次轮询之间的帧速率（第一次为 0）；
- tapActive / tapBytes：该 sink 自己的 tap 状态。

**判据：同一秒内两个 sink 的 framesPerSec 都 > 0 = 两路在写（双路）**；只有一个 > 0 = 单路。

主播放 sink 也已注册（owner=Main），所以 /debug/sinks 通常能看到两条：

- owner=Main：主播放器（LoopAudioSink / TapAudioSink）；
- owner=Preview：结果页预览。

返回里还有 audibleCount = 本次采样 framesPerSec>0 的 sink 数（含主路）：
audibleCount=2 就是主播放+预览同时出声，1 = 单路，0 = 都没写。
/debug/tap 默认只 tap 预览；要一起 tap 主路必须显式传 "main": true。
轮询示例：

   1..10 | % { (Invoke-RestMethod http://127.0.0.1:18765/debug/sinks).sinkStats |
     Select-Object id,sink,frames,framesPerSec,tapActive,tapBytes; Start-Sleep -Milliseconds 300 }

音频线程每 1s 还会打一条 tapDuty ... tapActive=... tapBytes=... ctrl=<identityHash>，
可对账“tap 设到了哪个 controller”。

## 退出后泄漏诊断（issue 00035）

`/debug/preview` 在页面释放后会 detach（409），所以**退出页面后**要看进程级端点：

```powershell
Invoke-RestMethod http://127.0.0.1:18765/debug/sinks
```

返回：

```json
{
  "activePreviewPlayers": 0,
  "activeAudioSinks": 0,
  "players": [],
  "sinks": [],
  "sweptPlayers": 0,
  "sweptSinks": 0
}
```

- `activePreviewPlayers / activeAudioSinks`：仍登记着的播放器 / AudioSink，**正常应为 0**；
- `players / sinks`：残留嫌疑项（id/owner/class）；
- 退出页面时 `PreviewPlayer.release()` 会先打 `preview player leak detected players=N sinks=M`，
  再按注册表 `stop() → clearMediaItems() → release()` 并兜底 `sink.release()`。

## 已知边界

- `setPcmTap` 在 sink 尚未 configure（`tapFormat == null`）时只记文件，等
  `onFormatConfigured` 再建文件；`previewTapActive` 此时可能是 false，播放开始后会变 true。
- `tapBytes` 是当前 tap 段的**已写字节**（不是累计文件长度）；关闭/重建会归零。
- 该 tap 是 debug 取证能力，release 包不包含 `/debug/tap` 端点。
