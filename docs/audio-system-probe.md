# 输出层实时指标（issue 00035）

面向"候选 #3 触发、候选 #1 不触发"的同一段声音叠加问题。只观测，不改播放路径；
只在 debug/v2 构建编译（`src/debug`），release 无此代码。

## 1. 指标定义

### M1 候选环路预算判定（候选相关，核心）
窗口 PCM 字节数与环预算比较，判定该候选走"整环带"还是"分块回退"：

- `aFrame = ceil(A_us * sr / 1e6)`，`bFrame = ceil(B_us * sr / 1e6)`，`loopFrames = bFrame - aFrame`
- `bandBytes = loopFrames * bytesPerFrame`
- `budgetBytes = heap / 6`（与 `RingBandSource.BUDGET_DIVISOR_* = 6` 同口径）
- 判定：`bandBytes <= budgetBytes` → BAND；否则 `FALLBACK(SIZE)`（1 秒块 + 块缓存 + 12s 前缀）
- 同时按候选累计 `degradeCount` 增量（回退路径越过 B 会触发 coverage-resume/degrade seek）

### M2 输出双账本（供给 vs 消费，判定叠加在 sink 上还是 sink 下）
200ms 采样，两者都换算成毫秒再与墙钟比较：

- 供给侧：已注册 sink 的累计写帧增量（`AudioSinkRegistry.stats`）
- 消费侧：`AudioTrack.getTimestamp().framePosition`（退化 `getPlaybackHeadPosition`）+ `getUnderrunCount()`
- `supplyExcess = 写的ms - 墙钟ms`，`headExcess = 播的ms - 墙钟ms`，`bufferMs = 播的 - 写的`
- `emptySupplyWindows`：5s 内"连续 ≥100ms 没有写入"的窗口数

### M3 会话/效果指纹（系统层，候选切换对账）
每个候选窗口首次出现时记一次：AudioTrack sessionId、track 采样率、buffer 容量、
performanceMode、混音输出采样率（`PROPERTY_OUTPUT_SAMPLE_RATE`）、输出设备、AudioEffect 描述符
（name/implementor/uuid/connectMode）。不同候选指纹数 >1 说明切候选时输出链被重建/换格式。

## 2. 计算与接入

| 位置 | 内容 |
|---|---|
| `app/src/debug/java/com/zjr/hesimusic/debug/AudioSystemProbe.kt:105` | `ensureStarted`：200ms 采样线程 |
| 同文件 `:122` | `tick()`：写帧/播放头/欠载/候选累计 |
| 同文件 `:358` | `bandVerdict()`：M1 公式（ceil 帧 + heap/6） |
| 同文件 `:407` | `resolveController()`：取 gateOwner=PREVIEW 的 controller，读 A/B 与格式 |
| 同文件 `:507` | `readEffects()`：`AudioEffect.queryEffects()` 描述符 |
| `app/src/debug/java/com/zjr/hesimusic/ui/loop/AudioSystemMeter.kt:30` | 面板行（候选账本/双账本/AudioTrack/音效路由） |
| `app/src/debug/java/com/zjr/hesimusic/ui/loop/LoopRealtimeMeter.kt:308` | 接入结果页"实时指标"面板（展开可见） |

日志：每秒一行 `LoopSys`；异常时 `LoopSys ALERT ...`。

## 3. 判据（异常标红）

- `candidateBandFallback`：任一候选判定 FALLBACK，且另一候选为 BAND（**就是候选差异**）
- `candidateDifference`：不同候选的 un/degrades/supplyExcess/verdict 不一致
- `supplyExcess > 80ms`：我们写进去的音频多于实时 → 叠加在 sink 之上
- `headExcess > 80ms` 或 `underrun` 近 3s 增长 → 消费侧多播/欠载重放 → 叠加在 AudioTrack 之下
- `queueGrowing`（bufferMs < -400ms）、`supplyGap`（5s 内 ≥2 个断供窗）
- `sessionChangedAcrossCandidates`：切候选后输出会话/采样率/效果链变了

## 4. 验证步骤

1. 装 debug/v2；进结果页，展开"实时指标"。
2. 候选 #1 → 接缝检查，播 ≥5s；候选 #3 → 接缝检查，播 ≥5s。
3. 读"候选账本"两行：窗口字节/预算/判定/degrade；读"输出双账本"与 AudioTrack 行。
4. 判读：
   - 两候选判定不同（一个 BAND 一个 FALLBACK）→ 候选相关差异已定位在**资源预算→引擎落地层**；
   - 判定相同但 `supplyExcess/headExcess/underrun` 只有一个候选变红 → 叠加在对应层；
   - 全部相同且无异常 → 见 §6。

## 5. 本机现场事实（2026-11-25，设备 e95221d0 / Android 16 / MIUI V816，app 2.6.60-v2）

```
logcat LoopPcmSource（同一设备、同一首歌 41017）：
21:38:24.337 RingBand select  bandBytes=33568920 heap=268435456 budget=44739242 divisor=6  ← 候选#1 A=87144 B=277444
21:38:56.043 RingBand fallback reason=SIZE bandBytes=45492148 budget=44739242 divisor=6     ← 候选#3 A=12748 B=270640
```

即用户机 heap=256MiB → 预算 44.74MB；候选#1 33.57MB **建环**，候选#3 45.49MB **回退（超 0.75MB）**。
测试机 heap=402MiB（预算 67MB）两个候选都建环 → 这正是"测试机复现不了、用户机必现"的原因。

系统层（`adb shell dumpsys media.audio_flinger`）：

- 输出线程：AudioOut_25（MIXER）`Sample rate: 48000 Hz`；本 app 两条 track 均 44100Hz 立体声、
  buffer 14144 帧（320ms）→ 44.1k→48k 的 SRC 发生在 **AudioFlinger**，不在 app 内。
- 效果链：本 app 所在输出线程 `0 Effect Chains`（**会话无 per-session AudioEffect**）；
  只有 AudioOut_D 的 session 0 挂 1 条链、2 个效果：
  MiSound（`Session 00000 Registered y Enabled n`，insert/tunneled/48k float/960 帧）、
  DAP_offload（Dolby Laboratories，`Enabled y`，插入式、tunneled/48k float/960 帧）。
- 本 app 同时存在 Main(48k, 空闲, 预填 15376 帧) 与 Preview(44.1k) 两条 track（不同 session）；
  flinger 历史日志出现同 session 44.1k→48k 换轨、以及相邻预览 track add/remove 重叠 80~115ms，
  说明"同一段错开约 100ms"在换轨窗口内是可达的（与候选无关，属重建时序）。
- 读取命令（全部只读）：
  `adb shell dumpsys media.audio_flinger`、`dumpsys audio`、`dumpsys media.audio_policy`；
  禁止录音，故不做任何采集。

## 6. 如果仍然测不到，叠加发生在哪一层

判定树：

1. M1 已给出候选差异（本机已成立）→ 差异层 = **预算判定改变引擎落地方式**（整环带 vs 分块回退），
   可疑点在回退路径的 coverage-resume/12s 前缀重放，而不是系统效果层。
2. M2 两个候选都正常（supply/head/underrun 均无差异）→ 应用侧数字输出（sink 写入 + AudioTrack 消费）
   没有第二份音频；叠加只能来自 **AudioFlinger 混音/全局效果/HAL**。而这三者都是候选无关的
   （同一 session、同一效果链、同一采样率），逻辑上不能只让 #3 响 → 该层可排除。
3. 若 M2 出现 headExcess/underrun 且只与 #3 相关 → 叠加在 **AudioTrack 及其下游**：欠载/换轨后
   旧 track 排空重放，或 AudioFlinger 重采样器在换轨窗口内重复输出。
4. 若 M2 出现 supplyExcess 且与 #3 相关 → 叠加在 **sink 之上**（引擎/数据源重复供给）。
5. 以上全否 → 只剩"用户主观听感"或设备 DAC/扬声器层；这一层不可在应用内证实，
   只能用换设备/蓝牙路由对照（不录音）间接排除。

## 7. 已知限制

- `AudioEffect` 的 enabled/是否挂到本会话，公开 API 读不到；面板只列设备效果描述符，
  per-session 链需 `dumpsys media.audio_flinger` 的 "Effect Chains / effects for session N"。
- AudioTrack 引用经 media3 `DefaultAudioSink.audioTrack` 反射取得（只取引用，随后全用公共 API）；
  取不到时面板显示"未取到(降级)"，M1/M3 仍可用。
- 面板/采样线程只在 debug 构建存在，release 不编译。
