#!/usr/bin/env bun
/**
 * tools/ab-final.ts —— 决定性的 A/B 抓音对比(接缝检查 SEAM vs 正常播放 FREE)。
 *
 * 只用 HTTP 调试协议(127.0.0.1:18765),不点坐标、不录音。
 *
 *   A 臂:候选 #3 (1s 分块回退路) + mode=SEAM + play=true
 *         断言 isPlaying && 位置推进 → 记 P_A → tap 抓 10s → 关 tap
 *   B 臂:play=false → mode=FREE → preview-seek-and-play(P_A)
 *         断言 isPlaying && 落点≈P_A → tap 抓 10s → 关 tap
 *
 * 取回:cmd /c "adb exec-out run-as <pkg> cat <file> > <out>"(二进制必须走 cmd 重定向)
 * 分析:50ms 短窗互相关求全局偏移(±2s)→ 按偏移逐 0.5s 窗算 corr 与残差 dB
 * 结论三选一:两模式一致 / 部分窗不同 / 无法对齐。
 *
 * 用法:bun run tools/ab-final.ts [--no-restart]
 */
import { spawnSync } from "node:child_process";
import { mkdirSync, writeFileSync, readFileSync, existsSync, statSync, unlinkSync } from "node:fs";
import { join, dirname, resolve } from "node:path";

// ---------------------------------------------------------------- 配置
const REPO = resolve(import.meta.dir, "..");
const PKG = "com.zjr.hesimusic.v2";
// 注意:AGP 的 namespace 是 com.zjr.hesimusic,applicationId 加了 .v2 后缀,
// 所以组件全名是 com.zjr.hesimusic.v2/com.zjr.hesimusic.MainActivity(不是 .v2.MainActivity)。
const ACTIVITY = process.env.AB_ACTIVITY || PKG + "/com.zjr.hesimusic.MainActivity";
const SERIAL = process.env.AB_SERIAL || "e95221d0";
const BASE = "http://127.0.0.1:18765";
const ROUTE = "loop/41017";
const CANDIDATE_INDEX = 3;          // 1-based,候选 #3 = 1s 分块回退路
const CAPTURE_MS = 10_000;          // 每臂抓 10 秒
const WINDOW_MS = 500;              // 逐窗 0.5 秒
const PROBE_MS = 50;                // 短窗 50ms
const MAX_LAG_MS = 2_000;           // 全局偏移搜索 ±2 秒
const CORR_SAME = 0.99;             // 一致判据(corr)
const DIFF_SAME_DB = -60;           // 一致判据(残差 dB)
const NO_RESTART = process.argv.includes("--no-restart");

const ADB = process.env.ANDROID_HOME
  ? join(process.env.ANDROID_HOME, "platform-tools", "adb.exe")
  : "adb";

const stamp = new Date().toISOString().replace(/[-:]/g, "").replace(/\..+$/, "").replace("T", "-");
const RUN_DIR = join(REPO, "e2e-artifacts", "ab-final-" + stamp);
mkdirSync(RUN_DIR, { recursive: true });

// ---------------------------------------------------------------- 工具
class Fail extends Error {
  step: string; detail: string;
  constructor(step: string, detail: string) { super("[" + step + "] " + detail); this.step = step; this.detail = detail; }
}
function assertv(cond: any, step: string, detail: string): asserts cond {
  if (!cond) throw new Fail(step, detail);
}
const logLines: string[] = [];
function log(msg: string) {
  const line = new Date().toISOString().slice(11, 23) + " " + msg;
  logLines.push(line);
  console.log(line);
}
const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));

function run(cmd: string[], what: string, maxBuffer = 8 * 1024 * 1024) {
  const r = spawnSync(cmd[0], cmd.slice(1), { encoding: "utf8", windowsHide: true, maxBuffer });
  if (r.error) throw new Fail(what, "spawn failed: " + r.error.message);
  return { code: r.status ?? -1, out: (r.stdout || "").trim(), err: (r.stderr || "").trim() };
}
function adb(args: string[], what = "adb") {
  return run([ADB, "-s", SERIAL, ...args], what);
}
function sh(cmd: string, what = "adb shell") {
  return adb(["shell", cmd], what);
}

async function httpGet(path: string) {
  const res = await fetch(BASE + path, { signal: AbortSignal.timeout(15_000) });
  const text = await res.text();
  let json: any = null;
  try { json = JSON.parse(text); } catch { /* ignore */ }
  assertv(res.ok, "HTTP GET " + path, "status=" + res.status + " body=" + text.slice(0, 300));
  return json;
}
async function httpPost(path: string, body: any = {}) {
  const res = await fetch(BASE + path, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(body),
    signal: AbortSignal.timeout(30_000),
  });
  const text = await res.text();
  let json: any = null;
  try { json = JSON.parse(text); } catch { /* ignore */ }
  assertv(res.ok, "HTTP POST " + path, "status=" + res.status + " body=" + text.slice(0, 400));
  return json;
}
async function snapshot() {
  const r = await httpGet("/debug/preview");
  assertv(r && r.snapshot, "GET /debug/preview", "no snapshot: " + JSON.stringify(r).slice(0, 300));
  return r.snapshot as any;
}
async function ui() {
  return (await httpGet("/debug/ui")) as any;
}

// ---------------------------------------------------------------- WAV 解析 / DSP
type Wav = {
  path: string; sampleRate: number; channels: number; bits: number;
  audioFormat: number; frames: number; dataBytes: number; mono: Float32Array;
};

function strAt(buf: Uint8Array, off: number, len: number) {
  let s = "";
  for (let i = 0; i < len; i++) s += String.fromCharCode(buf[off + i]);
  return s;
}

function parseWav(path: string): Wav {
  const buf = new Uint8Array(readFileSync(path));
  assertv(buf.byteLength > 44, "wav", path + " too small: " + buf.byteLength);
  assertv(strAt(buf, 0, 4) === "RIFF" && strAt(buf, 8, 4) === "WAVE", "wav", path + " not RIFF/WAVE");
  const dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  let off = 12;
  let fmt: { audioFormat: number; channels: number; sampleRate: number; bits: number } | null = null;
  let dataOff = -1, dataLen = 0;
  while (off + 8 <= buf.byteLength) {
    const id = strAt(buf, off, 4);
    const sz = dv.getUint32(off + 4, true);
    if (id === "fmt ") {
      fmt = {
        audioFormat: dv.getUint16(off + 8, true),
        channels: dv.getUint16(off + 10, true),
        sampleRate: dv.getUint32(off + 12, true),
        bits: dv.getUint16(off + 22, true),
      };
    } else if (id === "data") {
      dataOff = off + 8;
      dataLen = sz;
      if (dataOff + dataLen > buf.byteLength) dataLen = buf.byteLength - dataOff;
    }
    off += 8 + sz + (sz & 1);
  }
  assertv(fmt !== null && dataOff > 0, "wav", path + " missing fmt/data chunk");
  const f = fmt!;
  const bytesPerSample = Math.max(1, Math.floor(f.bits / 8));
  const frameBytes = bytesPerSample * Math.max(1, f.channels);
  const frames = Math.floor(dataLen / frameBytes);
  const mono = new Float32Array(frames);
  const ch = Math.max(1, f.channels);
  for (let i = 0; i < frames; i++) {
    let acc = 0;
    for (let c = 0; c < ch; c++) {
      const p = dataOff + i * frameBytes + c * bytesPerSample;
      let v: number;
      if (f.audioFormat === 3 || f.bits === 32) v = dv.getFloat32(p, true);
      else if (f.bits === 16) v = dv.getInt16(p, true) / 32768;
      else if (f.bits === 24) {
        const b0 = buf[p] | (buf[p + 1] << 8) | (buf[p + 2] << 16);
        const sign = (b0 & 0x800000) ? -1 : 1;
        v = (sign * (b0 & 0x7fffff)) / 8388608;
      } else if (f.bits === 8) v = (buf[p] - 128) / 128;
      else throw new Fail("wav", "unsupported bits=" + f.bits);
      acc += v;
    }
    mono[i] = acc / ch;
  }
  return {
    path, sampleRate: f.sampleRate, channels: ch, bits: f.bits,
    audioFormat: f.audioFormat, frames, dataBytes: dataLen, mono,
  };
}

function pearson(a: Float32Array, ai: number, b: Float32Array, bi: number, n: number) {
  let sa = 0, sb = 0, saa = 0, sbb = 0, sab = 0;
  for (let i = 0; i < n; i++) {
    const x = a[ai + i], y = b[bi + i];
    sa += x; sb += y; saa += x * x; sbb += y * y; sab += x * y;
  }
  const inv = 1 / n;
  const ma = sa * inv, mb = sb * inv;
  const va = saa * inv - ma * ma, vb = sbb * inv - mb * mb;
  const cov = sab * inv - ma * mb;
  const den = Math.sqrt(Math.max(va, 0) * Math.max(vb, 0));
  return den < 1e-12 ? NaN : cov / den;
}
function rms(a: Float32Array, at: number, n: number) {
  let s = 0;
  for (let i = 0; i < n; i++) { const x = a[at + i]; s += x * x; }
  return Math.sqrt(s / n);
}

/** 50ms 短窗求 B 相对 A 的偏移(样本)。返回每个探针的 best lag 与 corr。 */
function findGlobalOffset(a: Float32Array, b: Float32Array, sampleRate: number) {
  const n = Math.round((PROBE_MS / 1000) * sampleRate);
  const maxLag = Math.round((MAX_LAG_MS / 1000) * sampleRate);
  const coarse = 8;
  const probeStarts: number[] = [];
  const lastSafe = Math.min(a.length, b.length) - n - maxLag;
  for (let t = Math.round(1.0 * sampleRate); t < lastSafe; t += Math.round(1.5 * sampleRate)) {
    probeStarts.push(t);
  }
  const results: { probeSec: number; lag: number; corr: number }[] = [];
  for (const ai of probeStarts) {
    let bestLag = 0, bestCorr = -Infinity;
    for (let lag = -maxLag; lag <= maxLag; lag += coarse) {
      const bi = ai + lag;
      if (bi < 0 || bi + n > b.length) continue;
      const c = pearson(a, ai, b, bi, n);
      if (c > bestCorr) { bestCorr = c; bestLag = lag; }
    }
    // 细化 ±coarse
    for (let lag = bestLag - coarse + 1; lag <= bestLag + coarse - 1; lag++) {
      const bi = ai + lag;
      if (bi < 0 || bi + n > b.length) continue;
      const c = pearson(a, ai, b, bi, n);
      if (c > bestCorr) { bestCorr = c; bestLag = lag; }
    }
    results.push({ probeSec: ai / sampleRate, lag: bestLag, corr: bestCorr });
  }
  return results;
}

/** 局部时移诊断:窗口内让 B 在 ±maxLag 内找最佳 lag(先粗后细)。 */
function localLag(a: Float32Array, ai: number, b: Float32Array, bi: number, n: number, maxLag: number) {
  const coarse = 8;
  let bestLag = 0, bestCorr = -Infinity;
  for (let lag = -maxLag; lag <= maxLag; lag += coarse) {
    const j = bi + lag;
    if (j < 0 || j + n > b.length) continue;
    const c = pearson(a, ai, b, j, n);
    if (c > bestCorr) { bestCorr = c; bestLag = lag; }
  }
  for (let lag = bestLag - coarse + 1; lag <= bestLag + coarse - 1; lag++) {
    const j = bi + lag;
    if (j < 0 || j + n > b.length) continue;
    const c = pearson(a, ai, b, j, n);
    if (c > bestCorr) { bestCorr = c; bestLag = lag; }
  }
  return { lag: bestLag, corr: bestCorr };
}

function fmtNum(x: any, d = 1) {
  return typeof x === "number" && Number.isFinite(x) ? x.toFixed(d) : String(x);
}

/** 窗内局部时移诊断:在 ±maxLag 内找最佳 lag(粗 32 样本 + 细化),用于区分"整体位移"与"内容不同"。 */
function bestLocalLag(a: Float32Array, ai: number, b: Float32Array, bi: number, n: number, maxLag: number) {
  const coarse = 32;
  let bestLag = 0, bestCorr = -Infinity;
  for (let lag = -maxLag; lag <= maxLag; lag += coarse) {
    const j = bi + lag;
    if (j < 0 || j + n > b.length) continue;
    const c = pearson(a, ai, b, j, n);
    if (c > bestCorr) { bestCorr = c; bestLag = lag; }
  }
  for (let lag = bestLag - coarse + 1; lag <= bestLag + coarse - 1; lag++) {
    const j = bi + lag;
    if (j < 0 || j + n > b.length) continue;
    const c = pearson(a, ai, b, j, n);
    if (c > bestCorr) { bestCorr = c; bestLag = lag; }
  }
  return { lag: bestLag, corr: bestCorr };
}

/**
 * 题目口径的比较:50ms 短窗互相关求全局偏移(±2s)→ 用该偏移逐 0.5s 窗对齐 → 每窗 corr 与残差 dB。
 * posBaseMs 只用于把窗起点换算成歌曲位置,不参与计算。
 */
function comparePair(x: Wav, y: Wav, label: string, posBaseMs: number) {
  const sr = x.sampleRate;
  const probe = findGlobalOffset(x.mono, y.mono, sr);
  const good = probe.filter((p) => p.corr >= 0.7);
  const lags = good.map((p) => p.lag).sort((a, b) => a - b);
  const lag = lags.length ? lags[Math.floor(lags.length / 2)] : 0;
  const spread = lags.length ? lags[lags.length - 1] - lags[0] : Infinity;

  const winN = Math.round((WINDOW_MS / 1000) * sr);
  const maxLagLocal = Math.round(0.15 * sr);
  const windows: any[] = [];
  const usable = Math.min(x.frames, y.frames - Math.max(lag, 0));
  for (let start = 0; start + winN <= usable; start += winN) {
    const bi = start + lag;
    if (bi < 0 || bi + winN > y.frames) continue;
    const sigRms = rms(x.mono, start, winN);
    const c = pearson(x.mono, start, y.mono, bi, winN);
    let diffSum = 0;
    for (let i = 0; i < winN; i++) { const d = x.mono[start + i] - y.mono[bi + i]; diffSum += d * d; }
    const diffRms = Math.sqrt(diffSum / winN);
    const rel = sigRms > 1e-7 ? diffRms / sigRms : NaN;
    const diffDb = Number.isFinite(rel) ? 20 * Math.log10(Math.max(rel, 1e-12)) : null;
    const diffAbsDbFs = diffRms > 0 ? 20 * Math.log10(diffRms) : -Infinity;
    const sigDbFs = sigRms > 0 ? 20 * Math.log10(sigRms) : -Infinity;
    const ll = Number.isFinite(c) ? bestLocalLag(x.mono, start, y.mono, bi, winN, maxLagLocal) : { lag: 0, corr: NaN };
    windows.push({
      tStartSec: +(start / sr).toFixed(3),
      tEndSec: +((start + winN) / sr).toFixed(3),
      songPosMs: Math.round(posBaseMs + (start / sr) * 1000),
      corr: Number.isFinite(c) ? +c.toFixed(4) : null,
      diffDb: diffDb === null ? null : +diffDb.toFixed(1),
      diffAbsDbFs: Number.isFinite(diffAbsDbFs) ? +diffAbsDbFs.toFixed(1) : null,
      sigDbFs: Number.isFinite(sigDbFs) ? +sigDbFs.toFixed(1) : null,
      localLagMs: Number.isFinite(ll.lag) ? +(ll.lag / sr * 1000).toFixed(1) : null,
      localCorr: Number.isFinite(ll.corr) ? +ll.corr.toFixed(4) : null,
      silent: !(sigRms > 1e-4),
    });
  }

  // 反方检查:即使把"固定偏移"换成探针给出的任意候选值,看能得到的最好逐窗平均 corr。
  // 若最好的固定偏移也只有 ~0.2,说明问题不在"偏移选错",而在 A 的内容时间本身在跳。
  const candLags = Array.from(new Set(good.map((p) => p.lag)));
  let bestSingle: any = null;
  for (const cl of candLags) {
    const usableAll = Math.min(x.frames, y.frames - Math.max(cl, 0));
    if (usableAll <= winN) continue;
    let sum = 0, cnt = 0;
    for (let s = 0; s + winN <= usableAll; s += winN) {
      const c = pearson(x.mono, s, y.mono, s + cl, winN);
      if (Number.isFinite(c)) { sum += c; cnt++; }
    }
    if (cnt === 0) continue;
    const mean = sum / cnt;
    if (!bestSingle || mean > bestSingle.meanCorr) {
      bestSingle = { lagMs: +(cl / sr * 1000).toFixed(1), meanCorr: +mean.toFixed(4), windows: cnt };
    }
  }

  const valid = windows.filter((w) => !w.silent && w.corr !== null);
  const bad = valid.filter((w) => !(w.corr > CORR_SAME && (w.diffDb ?? -999) < DIFF_SAME_DB));
  const minCorr = valid.length ? Math.min(...valid.map((w) => w.corr)) : null;
  const maxDiff = valid.length ? Math.max(...valid.map((w) => w.diffDb ?? -999)) : null;
  const minDiff = valid.length ? Math.min(...valid.map((w) => w.diffDb ?? 999)) : null;
  const offsetStable = good.length >= 2 && Number.isFinite(spread) && spread <= 0.05 * sr;

  return {
    label,
    lagSamples: lag,
    lagMs: +(lag / sr * 1000).toFixed(2),
    spreadMs: Number.isFinite(spread) ? +(spread / sr * 1000).toFixed(2) : null,
    offsetStable,
    bestSingleOffset: bestSingle,
    probes: probe.map((p) => ({ tSec: +p.probeSec.toFixed(2), lagMs: +(p.lag / sr * 1000).toFixed(2), corr: +p.corr.toFixed(4) })),
    windows,
    valid,
    bad,
    summary: {
      windows: windows.length, validWindows: valid.length, badWindows: bad.length,
      minCorr, maxDiffDb: maxDiff, minDiffDb: minDiff,
      silentWindows: windows.length - valid.length,
      lagMs: +(lag / sr * 1000).toFixed(2),
      spreadMs: Number.isFinite(spread) ? +(spread / sr * 1000).toFixed(2) : null,
      offsetStable,
      bestSingleMeanCorr: bestSingle ? bestSingle.meanCorr : null,
      bestSingleLagMs: bestSingle ? bestSingle.lagMs : null,
    },
  };
}


// ---------------------------------------------------------------- 取文件
function deviceFilesDir() {
  return "/data/user/0/" + PKG + "/files";
}

/**
 * 取回二进制文件。必须是 cmd 重定向(adb exec-out 经管道会被 PowerShell 的 UTF-16/换行破坏),
 * 这里落一个临时 .bat 让 cmd 自己解析重定向,避免 node 的 shell 转义把路径引号搞坏。
 */
function pullViaCmd(deviceRel: string, outAbs: string) {
  const dev = deviceFilesDir() + "/" + deviceRel;
  const bat = join(RUN_DIR, "pull-" + Math.random().toString(36).slice(2) + ".bat");
  const lines = [
    "@echo off",
    '"' + ADB + '" -s ' + SERIAL + " exec-out run-as " + PKG + ' cat "' + dev + '" > "' + outAbs + '"',
    "exit /b %errorlevel%",
    "",
  ];
  writeFileSync(bat, lines.join("\r\n"), "ascii");
  const r = spawnSync("cmd", ["/d", "/s", "/c", bat], { encoding: "buffer", windowsHide: true });
  try { unlinkSync(bat); } catch { /* ignore */ }
  assertv(!r.error, "pull", "spawn cmd failed: " + (r.error && r.error.message));
  assertv((r.status ?? -1) === 0, "pull", "cmd exit=" + r.status + " stderr=" + String(r.stderr || "").slice(0, 300));
  assertv(existsSync(outAbs), "pull", "missing output " + outAbs);
  return statSync(outAbs).size;
}
function remoteSize(deviceRel: string): number | null {
  const r = sh('run-as ' + PKG + " stat -c %s " + 'files/' + deviceRel, "stat");
  if (r.code === 0) {
    const m = r.out.match(/^\d+$/m);
    if (m) return Number(m[0]);
  }
  const r2 = sh('run-as ' + PKG + " ls -l " + 'files/' + deviceRel, "ls");
  if (r2.code !== 0) return null;
  // -rw------- 1 u0_a123 u0_a123 1775556 2026-11-26 11:44 path
  const m2 = r2.out.match(/^\S+\s+\d+\s+\S+\s+\S+\s+(\d+)\s/m);
  return m2 ? Number(m2[1]) : null;
}

// ---------------------------------------------------------------- 主流程
const evidence: any = { stamp, runDir: RUN_DIR, steps: [], arms: {} };
function step(name: string, data: any = {}) {
  evidence.steps.push({ name, at: new Date().toISOString(), ...data });
  log("STEP " + name + (Object.keys(data).length ? " " + JSON.stringify(data) : ""));
}

/** 开 tap → 抓 CAPTURE_MS → 关 tap,全程断言真的在播、真的在写 PCM。 */
async function doCapture(label: string, name: string) {
  const tap = await httpPost("/debug/tap", { path: "evidence/" + name, main: false });
  assertv(tap.tapping === true, label + "/tap", "tapping=false: " + JSON.stringify(tap).slice(0, 300));
  assertv(tap.previewTapActive === true || (tap.sinkTapActive ?? 0) > 0, label + "/tap",
    "no active sink: " + JSON.stringify(tap).slice(0, 300));
  await sleep(1000);
  const s1 = await snapshot();
  assertv(s1.tapActive === true, label + "/tap", "snapshot.tapActive=false");
  assertv((s1.tapBytes ?? 0) > 0, label + "/tap", "tapBytes=" + s1.tapBytes + " (no PCM written)");
  await sleep(CAPTURE_MS - 1000);
  const s2 = await snapshot();
  assertv(s2.isPlaying === true, label + "/capture", "playback stopped mid-capture");
  const grow = (s2.tapBytes ?? 0) - (s1.tapBytes ?? 0);
  const rate = grow / ((CAPTURE_MS - 1000) / 1000);
  assertv(rate > 30_000 && rate < 900_000, label + "/capture", "implausible PCM write rate " + Math.round(rate) + " B/s");
  const close = await httpPost("/debug/tap", { path: "" });
  assertv(close.tapping === false, label + "/tap-close", JSON.stringify(close).slice(0, 300));
  step(label + "/capture", {
    wav: name, tapBytesAtClose: s2.tapBytes, growthBytes: grow, bytesPerSec: Math.round(rate),
    isPlaying: s2.isPlaying,
    tapAttach: { previewTapActive: tap.previewTapActive, sinkTapActive: tap.sinkTapActive, sinkTapTargets: tap.sinkTapTargets },
  });
  return { tapBytes: s2.tapBytes, rate };
}

async function main() {
  // ---------- 0. 预检
  const devs = adb(["devices"], "adb devices").out;
  assertv(new RegExp("^" + SERIAL + "\\s+device", "m").test(devs), "preflight", "device not available:\n" + devs);
  const ver = sh("dumpsys package " + PKG + " | grep -m1 versionName", "version").out;
  assertv(ver.includes("2.6.8"), "preflight", "expected 2.6.8x, got: " + ver);
  step("preflight", { serial: SERIAL, version: ver });

  // ---------- 1. 启动 app / forward / reconnect / navigate
  if (!NO_RESTART) {
    adb(["shell", "am", "force-stop", PKG], "force-stop");
    const started = adb(
      ["shell", "am", "start", "-W", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n", ACTIVITY],
      "am start",
    );
    assertv(/Status: ok/.test(started.out) || /Activity:/.test(started.out), "start", started.out.slice(0, 300) + " " + started.err.slice(0, 300));
    log("app started");
  }
  adb(["forward", "tcp:18765", "tcp:8765"], "forward");

  // 等调试服务就绪
  let ready = false;
  for (let i = 0; i < 40; i++) {
    try { await httpGet("/state"); ready = true; break; } catch { await sleep(500); }
  }
  assertv(ready, "http", "debug server not reachable at " + BASE);

  const rec = await httpPost("/debug/reconnect", {});
  assertv(rec.reconnected === true, "reconnect", JSON.stringify(rec));
  step("reconnect", { reconnected: rec.reconnected, controllerAgeMs: rec.controllerAgeMs });

  // navigate 钩子由 MainActivity 注册,冷启动后头几百毫秒可能还是 null(501),重试。
  let navOk = false;
  let navErr = "";
  for (let i = 0; i < 40 && !navOk; i++) {
    try {
      const nav = await httpPost("/navigate", { route: ROUTE });
      navOk = nav && (nav.navigated === true || nav.route === ROUTE);
      if (!navOk) navErr = JSON.stringify(nav).slice(0, 200);
    } catch (e: any) {
      navErr = String(e && e.message || e).slice(0, 200);
      await sleep(500);
    }
  }
  assertv(navOk, "navigate", "navigate never succeeded: " + navErr);
  let uiSnap: any = null;
  for (let i = 0; i < 40; i++) {
    try {
      uiSnap = await ui();
      if (uiSnap && uiSnap.route === ROUTE && (uiSnap.candidatesCount ?? 0) > 0) break;
    } catch { /* 页未就绪 */ }
    await sleep(500);
  }
  assertv(uiSnap && uiSnap.route === ROUTE, "navigate", "route=" + (uiSnap && uiSnap.route));
  // 注意:冷启动后 previewPlayer.isPrepared 在 Play 之前一直是 false,不能提前断言。
  assertv((uiSnap.candidatesCount ?? 0) >= CANDIDATE_INDEX, "navigate", "candidates=" + uiSnap.candidatesCount);
  step("navigate", { route: uiSnap.route, candidatesCount: uiSnap.candidatesCount, preparedBeforePlay: uiSnap.prepared, aMs: uiSnap.aMs, bMs: uiSnap.bMs });

  // ---------- 2. 选候选 #3,关掉任何残留 tap
  let cand: any = null;
  let candErr = "";
  for (let i = 0; i < 20; i++) {
    try {
      cand = await httpPost("/debug/candidate", { index: CANDIDATE_INDEX });
      if (cand && cand.ok === true && cand.selectedIndex === CANDIDATE_INDEX) break;
      candErr = JSON.stringify(cand).slice(0, 200);
    } catch (e: any) { candErr = String(e && e.message || e).slice(0, 200); }
    await sleep(400);
  }
  assertv(cand && cand.ok === true && cand.selectedIndex === CANDIDATE_INDEX, "candidate", "index=" + CANDIDATE_INDEX + " err=" + candErr);
  const uiAfterCand = await ui();
  assertv(uiAfterCand.selectedIndex === CANDIDATE_INDEX, "candidate", "ui.selectedIndex=" + uiAfterCand.selectedIndex);
  step("candidate", { selectedIndex: uiAfterCand.selectedIndex, aMs: uiAfterCand.aMs, bMs: uiAfterCand.bMs });

  const closed = await httpPost("/debug/tap", { path: "" });
  assertv(closed.tapping === false, "tap-reset", JSON.stringify(closed).slice(0, 300));
  await sleep(300);

  // ---------- 3. A 臂:SEAM + 候选#3
  const modeA = await httpPost("/debug/mode", { mode: "SEAM" });
  assertv(String(modeA.mode).toUpperCase() === "SEAM", "A/mode", JSON.stringify(modeA).slice(0, 300));
  let sA0: any = null;
  for (let i = 0; i < 20; i++) {
    sA0 = await snapshot();
    if (sA0.mode === "SEAM") break;
    await sleep(250);
  }
  assertv(sA0.mode === "SEAM", "A/mode", "snapshot.mode=" + sA0.mode);

  const playA = await httpPost("/debug/preview-play", { play: true });
  assertv(playA.ok === true, "A/play", JSON.stringify(playA).slice(0, 300));

  // 断言:prepared 且 在播(冷启动时 prepared 由 Play 触发)
  let p1: any = null, p2: any = null;
  const t0 = Date.now();
  while (Date.now() - t0 < 25_000) {
    p1 = await snapshot();
    if (p1.isPlaying === true && p1.prepared === true) break;
    await sleep(200);
  }
  assertv(p1 && p1.prepared === true, "A/playing", "prepared=false: " + JSON.stringify(p1 || {}).slice(0, 300));
  assertv(p1.isPlaying === true, "A/playing", "isPlaying=false: " + JSON.stringify(p1 || {}).slice(0, 300));
  // SEAM 必须真的走 SOURCE(接缝检查路),否则 A 臂测的不是接缝检查
  let sA1: any = p1;
  const tA1 = Date.now();
  while (Date.now() - tA1 < 10_000) {
    sA1 = await snapshot();
    if (sA1.engine === "SOURCE" && sA1.sourceActive === true) break;
    await sleep(200);
  }
  assertv(sA1.engine === "SOURCE" && sA1.sourceActive === true, "A/engine", "engine=" + sA1.engine + " sourceActive=" + sA1.sourceActive + " mode=" + sA1.mode);
  await sleep(1200);
  p2 = await snapshot();
  assertv(p2.isPlaying === true, "A/playing", "isPlaying dropped to false during advance check");
  const advA = (p2.liveDisplayMs ?? p2.displayMs) - (p1.liveDisplayMs ?? p1.displayMs);
  assertv(advA >= 600, "A/advancing", "position advanced only " + advA + "ms in ~1200ms");
  let P_A: number = p2.liveDisplayMs ?? p2.displayMs;
  assertv(typeof P_A === "number" && P_A > 0, "A/position", "bad P_A=" + P_A);

  // 抓取窗口必须完全落在循环窗 [A,B] 内:否则中途 B→A 回绕,FREE 臂会继续往前,
  // 两臂内容必然不同 —— 那是"循环"而不是"接缝检查"的差别,会污染结论。
  const winA = Number(p2.windowA_ms ?? 0);
  const winB = Number(p2.windowB_ms ?? 0);
  const safeFrom = winA + 5000;
  const safeTo = winB - CAPTURE_MS - 2000;
  let adjusted = false;
  if (winB > winA && (P_A < safeFrom || P_A > safeTo)) {
    const target = Math.max(winA + 5000, Math.min(safeFrom, safeTo - 1000));
    log("P_A=" + P_A + "ms 不在安全窗 [" + safeFrom + "," + safeTo + "],SEAM 内 seek 到 " + target + "ms");
    const sk = await httpPost("/debug/preview-seek", { positionMs: target });
    assertv(sk.ok === true, "A/seek", JSON.stringify(sk).slice(0, 300));
    const tSk = Date.now();
    let sA2: any = null;
    while (Date.now() - tSk < 15_000) {
      sA2 = await snapshot();
      const pos = sA2.liveDisplayMs ?? sA2.displayMs;
      if (sA2.isPlaying === true && Math.abs(pos - target) <= 500) break;
      await sleep(200);
    }
    assertv(sA2 && sA2.isPlaying === true, "A/seek", "not playing after seek");
    const land = sA2.liveDisplayMs ?? sA2.displayMs;
    assertv(Math.abs(land - target) <= 500, "A/seek", "landing " + land + " vs target " + target);
    await sleep(1200);
    const sA3 = await snapshot();
    assertv(sA3.isPlaying === true, "A/seek", "stopped after seek");
    P_A = sA3.liveDisplayMs ?? sA3.displayMs;
    assertv(P_A >= safeFrom && P_A <= safeTo, "A/seek", "P_A still outside safe window: " + P_A);
    adjusted = true;
    p2 = sA3;
  }
  assertv(!(winB > winA) || (P_A >= winA && P_A + CAPTURE_MS <= winB), "A/position",
    "capture window " + P_A + "+" + CAPTURE_MS + "ms exceeds loop [" + winA + "," + winB + "]");
  evidence.arms.A = {
    isPlaying: p2.isPlaying, P_A_ms: P_A, playerPositionMs: p2.playerPositionMs,
    advancedMs: advA, mode: p2.mode, engine: p2.engine, sourceActive: p2.sourceActive,
    windowA_ms: p2.windowA_ms, windowB_ms: p2.windowB_ms, repairedPositionToStayInsideLoop: adjusted,
  };
  step("A/playing", evidence.arms.A);

  // 清 logcat,让"回退路 overlap 日志"只属于本次 A 臂
  try { adb(["logcat", "-c"], "logcat-c"); } catch { /* ignore */ }

  // 开 tap 抓 A
  const nameA = "ab-final-" + stamp + "-A-seam.wav";
  await doCapture("A", nameA);

  // 抓一段 logcat 作为"回退路确实在跑"的旁证
  let logcatA = "";
  try { logcatA = adb(["logcat", "-d", "-t", "3000", "-v", "brief"], "logcat", 32 * 1024 * 1024).out; } catch (e) { log("logcat skipped: " + String(e)); }
  const overlapLines = logcatA.split(/\r?\n/).filter((l) => /overlap/i.test(l));
  evidence.overlapLines = overlapLines.length;
  writeFileSync(join(RUN_DIR, "logcat-A-tail.txt"), logcatA.slice(-400_000), "utf8");
  step("A/logcat", { overlapLines: overlapLines.length, sample: overlapLines.slice(-3) });

  // ---------- 4. B 臂:FREE + 同一位置 P_A
  const pauseB = await httpPost("/debug/preview-play", { play: false });
  assertv(pauseB.ok === true && pauseB.isPlaying === false, "B/pause", JSON.stringify(pauseB).slice(0, 300));
  await sleep(500);

  const modeB = await httpPost("/debug/mode", { mode: "FREE" });
  assertv(String(modeB.mode).toUpperCase() === "FREE", "B/mode", JSON.stringify(modeB).slice(0, 300));
  let sB0: any = null;
  for (let i = 0; i < 20; i++) {
    sB0 = await snapshot();
    if (sB0.mode === "FREE") break;
    await sleep(250);
  }
  assertv(sB0.mode === "FREE", "B/mode", "snapshot.mode=" + sB0.mode);

  const seekPlay = await httpPost("/debug/preview-seek-and-play", { positionMs: P_A });
  assertv(seekPlay.ok === true, "B/seek-play", JSON.stringify(seekPlay).slice(0, 300));
  assertv(seekPlay.isPlaying === true, "B/seek-play", "isPlaying=false after seek-and-play");
  const landDelta = Math.abs(Number(seekPlay.positionMsAfter) - P_A);
  assertv(landDelta <= 300, "B/landing", "landing " + seekPlay.positionMsAfter + " vs P_A " + P_A + " (Δ=" + landDelta + "ms)");
  assertv(String(seekPlay.mode).toUpperCase() === "FREE", "B/landing", "mode=" + seekPlay.mode);

  await sleep(1200);
  const bSnap = await snapshot();
  assertv(bSnap.isPlaying === true, "B/playing", "isPlaying=false after 1.2s");
  assertv(Math.abs((bSnap.liveDisplayMs ?? bSnap.displayMs) - P_A) <= 2000, "B/playing", "position drifted: " + bSnap.liveDisplayMs + " vs P_A " + P_A);
  evidence.arms.B = {
    isPlaying: bSnap.isPlaying, P_A_ms: P_A, landingAfterMs: seekPlay.positionMsAfter,
    landingDeltaMs: landDelta, liveDisplayMs: bSnap.liveDisplayMs, mode: bSnap.mode, engine: bSnap.engine,
  };
  step("B/playing", evidence.arms.B);

  const nameB = "ab-final-" + stamp + "-B-free.wav";
  await doCapture("B", nameB);

  // ---------- 4b. 对照臂 C:FREE 同位置再抓一次。
  // 两段 FREE 若不能逐窗 corr≈1、偏移恒定,说明抓音/分析方法本身有问题,
  // 那么 A vs B 的任何差异都不能作为结论 —— 这是本次测量的自校验。
  const pauseC = await httpPost("/debug/preview-play", { play: false });
  assertv(pauseC.ok === true && pauseC.isPlaying === false, "C/pause", JSON.stringify(pauseC).slice(0, 300));
  await sleep(400);
  const seekC = await httpPost("/debug/preview-seek-and-play", { positionMs: P_A });
  assertv(seekC.ok === true && seekC.isPlaying === true, "C/seek-play", JSON.stringify(seekC).slice(0, 300));
  const landC = Math.abs(Number(seekC.positionMsAfter) - P_A);
  assertv(landC <= 300, "C/landing", "landing " + seekC.positionMsAfter + " vs P_A " + P_A);
  await sleep(1200);
  const cSnap = await snapshot();
  assertv(cSnap.isPlaying === true, "C/playing", "isPlaying=false");
  evidence.arms.C = { isPlaying: cSnap.isPlaying, landingDeltaMs: landC, liveDisplayMs: cSnap.liveDisplayMs, mode: cSnap.mode, engine: cSnap.engine };
  step("C/playing", evidence.arms.C);
  const nameC = "ab-final-" + stamp + "-C-free-control.wav";
  await doCapture("C", nameC);

  // ---------- 5. 取回三份 wav(必须 cmd 重定向)
  const outA = join(RUN_DIR, "A-seam.wav");
  const outB = join(RUN_DIR, "B-free.wav");
  const outC = join(RUN_DIR, "C-free-control.wav");
  const sizeA = pullViaCmd("evidence/" + nameA, outA);
  const sizeB = pullViaCmd("evidence/" + nameB, outB);
  const sizeC = pullViaCmd("evidence/" + nameC, outC);
  const remoteA = remoteSize("evidence/" + nameA);
  const remoteB = remoteSize("evidence/" + nameB);
  const remoteC = remoteSize("evidence/" + nameC);
  assertv(sizeA > 44 + 1000 && sizeB > 44 + 1000 && sizeC > 44 + 1000, "pull", "a wav too small: " + sizeA + "/" + sizeB + "/" + sizeC);
  assertv(remoteA === null || remoteA === sizeA, "pull", "A size mismatch local=" + sizeA + " remote=" + remoteA);
  assertv(remoteB === null || remoteB === sizeB, "pull", "B size mismatch local=" + sizeB + " remote=" + remoteB);
  assertv(remoteC === null || remoteC === sizeC, "pull", "C size mismatch local=" + sizeC + " remote=" + remoteC);
  for (const [rel, out] of [
    ["evidence/" + nameA + ".jsonl", join(RUN_DIR, "A-seam.wav.jsonl")],
    ["evidence/" + nameB + ".jsonl", join(RUN_DIR, "B-free.wav.jsonl")],
    ["evidence/" + nameC + ".jsonl", join(RUN_DIR, "C-free-control.wav.jsonl")],
  ] as [string, string][]) {
    try { pullViaCmd(rel, out); } catch (e) { log("sidecar pull skipped: " + rel); }
  }
  // 根目录固定名副本,方便找
  try {
    writeFileSync(join(REPO, "e2e-artifacts", "ab-final-A-seam.wav"), readFileSync(outA));
    writeFileSync(join(REPO, "e2e-artifacts", "ab-final-B-free.wav"), readFileSync(outB));
  } catch (e) { log("root copy skipped: " + String(e)); }
  step("pull", { A: { bytes: sizeA, remote: remoteA }, B: { bytes: sizeB, remote: remoteB }, C: { bytes: sizeC, remote: remoteC } });

  // ---------- 6. 分析(A vs B 为主,B vs C 为方法自校验)
  const wavA = parseWav(outA);
  const wavB = parseWav(outB);
  const wavC = parseWav(outC);
  assertv(wavA.sampleRate === wavB.sampleRate && wavB.sampleRate === wavC.sampleRate, "analysis",
    "sampleRate mismatch " + [wavA.sampleRate, wavB.sampleRate, wavC.sampleRate].join("/"));
  assertv(wavA.channels === wavB.channels && wavB.channels === wavC.channels, "analysis",
    "channels mismatch " + [wavA.channels, wavB.channels, wavC.channels].join("/"));
  const sr = wavA.sampleRate;

  const mainCmp = comparePair(wavA, wavB, "A(SEAM) vs B(FREE)", P_A);
  const ctrlCmp = comparePair(wavB, wavC, "B(FREE) vs C(FREE, 对照)", P_A);

  const tableOf = (cmp: any) => cmp.windows.map((w: any) =>
    [w.tStartSec.toFixed(2) + "-" + w.tEndSec.toFixed(2) + "s", String(w.corr), String(w.diffDb),
      String(w.sigDbFs), String(w.localLagMs), String(w.localCorr)].join("\t"));
  writeFileSync(join(RUN_DIR, "windows.tsv"),
    "window\tcorr\tdiffDb\tsigDbFs\tlocalLagMs\tlocalCorr\n" + tableOf(mainCmp).join("\n") + "\n", "utf8");
  writeFileSync(join(RUN_DIR, "windows-control.tsv"),
    "window\tcorr\tdiffDb\tsigDbFs\tlocalLagMs\tlocalCorr\n" + tableOf(ctrlCmp).join("\n") + "\n", "utf8");

  log("---- [" + mainCmp.label + "] 逐 0.5s 窗 ----");
  log("window\tcorr\tdiffDb\tsigDbFs\tlocalLagMs\tlocalCorr");
  for (const t of tableOf(mainCmp)) log(t);
  log("---- [" + ctrlCmp.label + "] 逐 0.5s 窗(方法自校验)----");
  log("window\tcorr\tdiffDb\tsigDbFs\tlocalLagMs\tlocalCorr");
  for (const t of tableOf(ctrlCmp)) log(t);

  // 对照臂必须成立:两段 FREE 同位置应当逐窗 corr≈1、残差极低、偏移恒定。
  const controlOk = ctrlCmp.valid.length > 0 && ctrlCmp.bad.length === 0 && ctrlCmp.offsetStable === true;

  let verdictCode: string;
  let verdictText: string;
  let reason = "";
  if (!controlOk) {
    verdictCode = "CONTROL_FAILED";
    verdictText = "测量无效(对照组不成立)";
    reason = "FREE vs FREE 对照未通过:corr 最低 " + fmtNum(ctrlCmp.summary.minCorr, 4) +
      ",不一致窗 " + ctrlCmp.bad.length + "/" + ctrlCmp.summary.validWindows +
      ",偏移极差 " + fmtNum(ctrlCmp.summary.spreadMs, 1) + "ms —— 抓音或分析链路有问题,不能用 A vs B 下结论";
  } else if (mainCmp.valid.length === 0) {
    verdictCode = "UNALIGNED";
    verdictText = "无法对齐";
    reason = "A/B 没有可用窗口(全静音或太短)";
  } else if (mainCmp.bad.length === 0 && mainCmp.offsetStable === true) {
    verdictCode = "SAME";
    verdictText = "两模式一致(PCM 相同)";
  } else {
    verdictCode = "PARTIAL";
    verdictText = "部分窗不同";
    if (mainCmp.offsetStable !== true) {
      reason = "不存在固定偏移:50ms 探针偏移极差 " + fmtNum(mainCmp.summary.spreadMs, 1) +
        "ms,A 的内容时间相对 B 在跳变;按中位偏移逐窗比," + mainCmp.bad.length + "/" + mainCmp.summary.validWindows + " 窗不一致";
    } else {
      reason = "固定偏移下 " + mainCmp.bad.length + "/" + mainCmp.summary.validWindows + " 窗不一致";
    }
  }

  const analysis = {
    verdict: verdictCode, verdictText, reason,
    thresholds: { corrSame: CORR_SAME, diffSameDb: DIFF_SAME_DB, windowMs: WINDOW_MS, probeMs: PROBE_MS, maxLagMs: MAX_LAG_MS },
    definition: {
      corr: "Pearson 相关(窗内去均值)",
      diffDb: "20*log10(rms(A-B)/rms(A))(相对残差,dB;-240 表示逐样本相同)",
      diffAbsDbFs: "残差的绝对电平 dBFS",
      songPosMs: "该窗在歌曲里的位置(= P_A + 窗起点)",
    },
    capturedPositionMs: P_A,
    control: { ok: controlOk, ...ctrlCmp },
    main: mainCmp,
    arms: { A: evidence.arms.A, B: evidence.arms.B, C: evidence.arms.C },
    wav: {
      A: { path: outA, ...meta(wavA) },
      B: { path: outB, ...meta(wavB) },
      C: { path: outC, ...meta(wavC) },
    },
    steps: evidence.steps,
  };
  writeFileSync(join(RUN_DIR, "analysis.json"), JSON.stringify(analysis, null, 2), "utf8");
  evidence.analysis = analysis;

  log("---- 结论:" + verdictText + " ----");
  log(JSON.stringify({
    controlOk, controlLagMs: ctrlCmp.summary.lagMs, controlSpreadMs: ctrlCmp.summary.spreadMs,
    controlMinCorr: ctrlCmp.summary.minCorr,
    mainLagMs: mainCmp.summary.lagMs, mainSpreadMs: mainCmp.summary.spreadMs,
    mainMinCorr: mainCmp.summary.minCorr, badWindows: mainCmp.bad.length, total: mainCmp.windows.length,
  }));

  // 人读结论(中文,≤15 行)
  const md: string[] = [];
  md.push("# A/B 抓音结论(" + stamp + ")");
  md.push("");
  md.push("- " + SERIAL + " / " + PKG + " 2.6.84(debug),候选 #" + CANDIDATE_INDEX + ",P_A=" + P_A + "ms,每臂 " + (CAPTURE_MS / 1000) + "s");
  md.push("- A=SEAM+SOURCE(" + (evidence.arms.A?.engine ?? "?") + ");B/C=FREE+M3;A 臂 logcat input-overlap 行 " + (evidence.overlapLines ?? "?"));
  md.push("- 对照 B vs C:偏移 " + ctrlCmp.summary.lagMs + "ms(极差 " + ctrlCmp.summary.spreadMs + "ms),corr 最低 " +
    fmtNum(ctrlCmp.summary.minCorr, 4) + ",残差 ≤" + fmtNum(ctrlCmp.summary.maxDiffDb, 1) + " dB,不一致窗 " + ctrlCmp.bad.length + "/" + ctrlCmp.summary.validWindows +
    (controlOk ? " → 方法成立" : " → 方法不成立"));
  md.push("- A vs B 最佳单一固定偏移 " + mainCmp.summary.bestSingleLagMs + "ms 时逐窗平均 corr=" + mainCmp.summary.bestSingleMeanCorr);
  md.push("- A vs B:偏移 " + mainCmp.summary.lagMs + "ms(极差 " + mainCmp.summary.spreadMs + "ms),corr 最低 " +
    fmtNum(mainCmp.summary.minCorr, 4) + ",残差 " + fmtNum(mainCmp.summary.minDiffDb, 1) + "~" + fmtNum(mainCmp.summary.maxDiffDb, 1) + " dB");
  md.push("- 不一致窗 " + mainCmp.bad.length + "/" + mainCmp.summary.validWindows);
  for (const w of mainCmp.bad.slice(0, 5)) {
    md.push("  - " + w.tStartSec.toFixed(2) + "-" + w.tEndSec.toFixed(2) + "s(歌曲 " + w.songPosMs + "ms) corr=" + w.corr +
      " diff=" + w.diffDb + "dB 局部lag=" + w.localLagMs + "ms");
  }
  if (mainCmp.bad.length > 5) md.push("  - …其余见 windows.tsv");
  md.push("");
  md.push("**结论:" + verdictText + (reason ? "(" + reason + ")" : "") + "**");
  writeFileSync(join(RUN_DIR, "conclusion.md"), md.join("\n") + "\n", "utf8");
  console.log("\n" + md.join("\n"));
  return analysis;
}

function meta(w: Wav) {
  return { sampleRate: w.sampleRate, channels: w.channels, bits: w.bits, audioFormat: w.audioFormat, frames: w.frames, seconds: +(w.frames / w.sampleRate).toFixed(3), dataBytes: w.dataBytes };
}

// ---------------------------------------------------------------- 入口
let exitCode = 0;
try {
  const analysis = await main();
  evidence.verdict = { code: analysis.verdict, text: analysis.verdictText };
} catch (e: any) {
  exitCode = 2;
  const isFail = e instanceof Fail;
  evidence.failure = { step: isFail ? e.step : "internal", detail: isFail ? e.detail : String(e && e.stack || e) };
  log("FAILED " + (isFail ? "[" + e.step + "] " + e.detail : String(e && e.stack || e)));
} finally {
  try { writeFileSync(join(RUN_DIR, "run.json"), JSON.stringify(evidence, null, 2), "utf8"); } catch { /* ignore */ }
  try { writeFileSync(join(RUN_DIR, "run.log.txt"), logLines.join("\n") + "\n", "utf8"); } catch { /* ignore */ }
  // 硬性纪律:恢复方向锁定
  const r = adb(["shell", "settings", "put", "system", "accelerometer_rotation", "0"], "restore-rotation");
  log("restore accelerometer_rotation=0 -> exit=" + r.code + " " + r.err);
}
process.exit(exitCode);
