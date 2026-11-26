// issue 00035 取证:判断 tap PCM 里是否出现"同一段音频被播两次"(双路/回声)。
//
// 用法:
//   bun run tools/loop-tap-duplicate.ts <tap.wav> [--loopMs 12345] [--maxLagMs 700] [--minLagMs 15]
//
// 判定口径:
// - 单路正常播放时,输出与"自己 15~700ms 之前的片段"相关性很低(音乐在这么短的延迟上
//   几乎不自相似;串音/回声/两路错位播放则会出现一个明显的滞后副本);
// - 对每个 250ms 分析窗,在 [minLagMs, maxLagMs] 扫描归一化互相关,取最大值;
// - 排除接近 loop 周期 L 的滞后(那是有意的 B→A 环回,不是 bug);
// - corr >= 0.85 记一个"可疑窗";>= 0.95 记"强可疑窗";同时输出该窗的滞后 ms。
// 退出码:0 = 未见延迟副本;1 = 可疑(>=2 个强可疑窗 / >=5% 窗可疑)。
import { readFileSync } from "node:fs";

const args = process.argv.slice(2);
if (args.length < 1) {
  console.error("usage: loop-tap-duplicate.ts <tap.wav> [--loopMs N] [--minLagMs N] [--maxLagMs N]");
  process.exit(2);
}
const wavPath = args[0];
const opt = (name: string, def: number) => {
  const i = args.indexOf("--" + name);
  return i >= 0 ? Number(args[i + 1]) : def;
};
const loopMs = opt("loopMs", 0);
const minLagMs = Math.max(5, opt("minLagMs", 15));
const maxLagMs = Math.max(minLagMs + 10, opt("maxLagMs", 700));
const windowMs = opt("windowMs", 250);
const stepMs = opt("stepMs", 100);

const buf = readFileSync(wavPath);
if (buf.toString("ascii", 0, 4) !== "RIFF") {
  console.error("not a RIFF/WAV file: " + wavPath);
  process.exit(2);
}
let pos = 12, sr = 0, channels = 0, bits = 0, dataOff = 0, dataLen = 0;
while (pos + 8 <= buf.length) {
  const id = buf.toString("ascii", pos, pos + 4);
  const size = buf.readUInt32LE(pos + 4);
  if (id === "fmt ") {
    channels = buf.readUInt16LE(pos + 10);
    sr = buf.readUInt32LE(pos + 12);
    bits = buf.readUInt16LE(pos + 22);
  }
  if (id === "data") {
    dataOff = pos + 8;
    dataLen = Math.min(size, buf.length - dataOff);
    break;
  }
  pos += 8 + size + (size % 2);
}
if (!sr || !channels || bits !== 16) {
  console.error("unsupported wav: sr=" + sr + " ch=" + channels + " bits=" + bits + " (需要 16-bit PCM)");
  process.exit(2);
}
const bytesPerFrame = 2 * channels;
const totalFrames = Math.floor(dataLen / bytesPerFrame);
const framesPerMs = sr / 1000;
const samples = new Float32Array(totalFrames);
for (let f = 0; f < totalFrames; f++) {
  const off = dataOff + f * bytesPerFrame;
  let sum = 0;
  for (let c = 0; c < channels; c++) sum += buf.readInt16LE(off + c * 2);
  samples[f] = sum / channels;
}
console.log(
  "wav=" + wavPath + " sr=" + sr + " ch=" + channels + " frames=" + totalFrames +
  " (" + (totalFrames / sr).toFixed(2) + "s) loopMs=" + (loopMs || "n/a") +
  " lag=" + minLagMs + ".." + maxLagMs + "ms window=" + windowMs + "ms",
);

const winFrames = Math.round((windowMs / 1000) * sr);
const stepFrames = Math.max(1, Math.round((stepMs / 1000) * sr));
const lagFramesMin = Math.round((minLagMs / 1000) * sr);
const lagFramesMax = Math.round((maxLagMs / 1000) * sr);

function norm(a: Float32Array, from: number, len: number): number {
  let s = 0;
  for (let i = 0; i < len; i++) {
    const v = a[from + i];
    s += v * v;
  }
  return Math.sqrt(s / len) || 1e-9;
}

/** 归一化互相关:窗 [w0,w0+len) 与信号 [w0-lag, w0-lag+len)。 */
function corrAt(w0: number, len: number, lag: number, normA: number): number {
  const b = w0 - lag;
  if (b < 0 || w0 + len > totalFrames) return 0;
  let dot = 0;
  let energyB = 0;
  for (let i = 0; i < len; i++) {
    const vb = samples[b + i];
    dot += samples[w0 + i] * vb;
    energyB += vb * vb;
  }
  const denom = normA * Math.sqrt(energyB / len);
  return denom > 1e-9 ? dot / (len * denom) : 0;
}

type Hit = { atMs: number; lagMs: number; corr: number };
const hits: Hit[] = [];
let analyzed = 0;
let skippedLoop = 0;

for (let w0 = lagFramesMax; w0 + winFrames <= totalFrames; w0 += stepFrames) {
  const atMs = (w0 / sr) * 1000;
  const normA = norm(samples, w0, winFrames);
  let best = 0;
  let bestLag = 0;
  // 1ms 步进:两路错位通常在 10~300ms,1ms 足够定位。
  const lagStep = Math.max(1, Math.round(sr / 1000));
  for (let lag = lagFramesMin; lag <= lagFramesMax; lag += lagStep) {
    const lagMs = (lag / sr) * 1000;
    if (loopMs > 0 && Math.abs(lagMs - loopMs) <= 12) {
      skippedLoop++;
      continue;
    }
    const c = corrAt(w0, winFrames, lag, normA);
    if (c > best) {
      best = c;
      bestLag = lag;
    }
  }
  analyzed++;
  if (best >= 0.85) {
    hits.push({ atMs: Math.round(atMs), lagMs: Math.round((bestLag / sr) * 1000), corr: Number(best.toFixed(3)) });
  }
}

// 只保留局部最强(同一段连续窗只报一次),便于人读。
const strong = hits.filter((h) => h.corr >= 0.95);
const suspiciousRatio = analyzed > 0 ? hits.length / analyzed : 0;
console.log("windows analyzed=" + analyzed + " suspicious=" + hits.length +
  " strong=" + strong.length + " (loop-lag skipped=" + skippedLoop + ")");
for (const h of hits.slice(0, 30)) {
  console.log("  suspicious atMs=" + h.atMs + " lag=" + h.lagMs + "ms corr=" + h.corr);
}
const fail = strong.length >= 2 || suspiciousRatio >= 0.05;
console.log("");
console.log(fail
  ? "VERDICT: SUSPICIOUS (tap PCM 里存在明显的滞后副本 —— 疑似同一段音频被播两次)"
  : "VERDICT: OK (未发现 15~" + maxLagMs + "ms 范围内的延迟副本)");
console.log("JSON " + JSON.stringify({
  wav: wavPath,
  sampleRate: sr,
  analyzedWindows: analyzed,
  suspiciousWindows: hits.length,
  strongWindows: strong.length,
  suspiciousRatio: Number(suspiciousRatio.toFixed(4)),
  verdict: fail ? "SUSPICIOUS" : "OK",
  top: hits.slice(0, 20),
}));
process.exit(fail ? 1 : 0);
