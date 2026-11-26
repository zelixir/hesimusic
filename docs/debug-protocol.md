# 调试协议与调试纪律

> 本文件是**强制规矩**：所有自动化验证一律走 HTTP 调试协议，**禁止点击屏幕坐标**。

## 一、为什么禁止点坐标

点坐标的四个硬伤（都真实发生过）：

1. **不可迁移**：控件位置随字体、密度、滚动位置、机型变化，换个设备全废。
2. **不可断言**：点完不知道有没有点中，只能靠"看结果猜"，于是把"没生效"误判成"功能正常"。
3. **会污染结论**：点歪了 → 页面没进结果页 → 读到的计数器全是 0 → 被当成"没有异常"。
4. **不可重复**：同一次会话里两次点击落在不同控件上，前后数据没法对比。

因此：**脚本里出现 `adb shell input tap` 即视为违规**，必须改成协议调用。

## 二、规则

1. 自动化脚本只允许：`GET` 读状态、`POST` 发命令；所有操作都必须有返回体可断言。
2. **缺端点就补端点**，不允许用坐标绕过。补端点要让命令走 ViewModel 的正式路径，不要伪造 UI 事件。
3. 端点返回必须可断言：成功要有 `{ok:true,...}` 或等价结构，失败要有 `{error:...}` 与明确状态码。
4. 位置参数（例如选中第几个候选）用**索引**，不用屏幕坐标。
5. 仅在"给人看的手工操作说明"里可以出现坐标，且必须标注"手动"。

## 三、启用方式

```powershell
adb -s <serial> forward tcp:18765 tcp:8765
$base = "http://127.0.0.1:18765"
```

协议只在 debug/v2 构建注册；release/prod 不开启。

## 四、现有端点

### 状态（GET，只读）

| 端点 | 说明 |
|---|---|
| `/state` | 全局状态：播放、预览快照、sink 账本、`pcmEcho`、`audioTrack`、`seamProfile`、`gateViolations`、`duplicateWrite`、`playbackConfig` 等 |
| `/debug/preview` | 预览播放器快照（mode/engine/A/B/pos/isPlaying/error） |
| `/debug/sinks` | sink 与 AudioTrack 账本（fps、frames、gateOwner、alive、RTP、backlog） |
| `/debug/frame-gaps` | 帧缺口统计 |
| `/player` | 主播放状态 |
| `/analysis` | 分析页状态（`candidates`、`selected` 等） |
| `/library/songs`、`/library/playlists`、`/song/{id}` | 曲库 |

### 命令（POST）

| 端点 | 请求体 | 说明 |
|---|---|---|
| `/navigate` | `{"route":"loop/41017"}` | 页面跳转 |
| `/player/{cmd}` | 视命令 | 主播放控制（play/pause/next/prev/seek…） |
| `/loop/enter` | `{"songId":41017}` | 进分析页 |
| `/loop/exit` | — | 出分析页 |
| `/analyze` | `{"songId":...}` | 触发分析 |
| `/confirm` / `/demote` / `/delete` / `/cancelAnalysis` | — | 结果页操作 |
| `/debug/seam` | `{"enabled":true}` | 切「接缝检查」 |
| `/debug/source-mode` | `{"source":true}` | 切 SOURCE / M3′ |
| `/debug/preview-seek` | `{"positionMs":...}` | 预览 seek |
| `/debug/tap` | `{"path":"evidence/x.wav","main":false}` | 把 sink 实际输出写成 WAV（仅自己目录） |
| `/debug/reconnect` | — | 重建 MediaController（`/player/*` 返回 503 时先调它） |
| `/debug/invariant` | `{"name":...}` | 注入不变量故障，用于测试 |

### 待补（当前缺口）

| 端点 | 用途 |
|---|---|
| `POST /debug/candidate {"index":n}` | 选中第 n 个候选（替代点候选列表） |
| `GET /debug/ui` | 当前屏幕关键状态（selectedIndex/mode/prepared/isPlaying），用于断言"确实进到目标状态" |

## 五、标准测量流程

```powershell
$base = "http://127.0.0.1:18765"
# 1) 就位（每次先做，避免 503 / 未进页面）
Invoke-RestMethod -Method Post "$base/debug/reconnect" -Body '{}' -ContentType 'application/json'
Invoke-RestMethod -Method Post "$base/navigate" -Body '{"route":"loop/41017"}' -ContentType 'application/json'
Start-Sleep -Seconds 5
# 2) 选候选 + 选模式（补齐后可用）
Invoke-RestMethod -Method Post "$base/debug/candidate" -Body '{"index":3}' -ContentType 'application/json'
Invoke-RestMethod -Method Post "$base/debug/seam" -Body '{"enabled":true}' -ContentType 'application/json'
# 3) 起播，并**断言真的在播**（否则后面所有数字无意义）
Invoke-RestMethod -Method Post "$base/player/play" -Body '{"songId":41017}' -ContentType 'application/json'
$p = Invoke-RestMethod "$base/debug/preview"
if (-not $p.snapshot.isPlaying) { throw "播放未启动，数据无效" }
# 4) 采样
Invoke-RestMethod "$base/state" | ConvertTo-Json -Depth 6
```

**关键纪律：先断言 `isPlaying=true` 且播放位置在推进，再读任何计数器。** 历史上多次因为"没在播却读到 0"得出错误结论。

## 六、断言清单（每次测量前逐条过）

- [ ] `/debug/preview` 的 `prepared=true`、`isPlaying=true`、位置在增长
- [ ] `/debug/ui`（补齐后）显示的目标候选索引与预期一致
- [ ] `/debug/sinks` 的 `gateOwner` 与"谁该出声"一致
- [ ] 采样窗口 ≥ 6 秒，且至少 3 个采样点
- [ ] 结论里必须写清：采样时**确实在播**的证据

## 七、反面教材（本项目真实事故）

| 事故 | 原因 | 教训 |
|---|---|---|
| 抓到 57 字节的 WAV，却据此判断"没有重复" | 播放根本没起来，tap 没挂上 | 先断言 isPlaying 与 tapActive |
| `blocked` 从 0 涨到 286，被当成"两路播放" | 空闲泵重试也会被计成违规 | 区分 idle 与 audible |
| 用 `>0.7` 的互相关阈值判"无重复" | 等幅叠加理论上界只有 0.5，阈值永远不能触发 | 阈值必须按理论上界设 |
| 连续三版装机后预览播不出来 | 一次打包多个改动，无法二分 | 一次只改一件事，装完先验"能出声" |
