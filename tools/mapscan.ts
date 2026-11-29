import { readFileSync } from "node:fs";

/**
 * 全程 0.5s 步进源定位（长抓取版）。
 * 用法: node --experimental-strip-types mapscan.ts <capture.wav> <full-src.wav> [maxSec]
 *
 * 与旧版相同的归一化互相关；区别：
 *  - 不再限制前 10s，默认扫完整抓取；
 *  - 先全局定位首窗，之后按 "上一窗源位置 + 0.5s" 做窄搜索（±160 样本），
 *    失败再放宽到 ±2s，仍失败则全局重定位（覆盖 loop 回绕/大跳块）；
 *  - 全采样率细搜索到 1 样本，输出 off 整数与 step，便于判定 ±1 样本。
 */
function readWav(p: string) {
  const b = readFileSync(p);
  let off = 12, ds = -1, dl = 0, ch = 1, sr = 44100;
  while (off + 8 <= b.length) {
    const id = b.toString("ascii", off, off + 4);
    const sz = b.readUInt32LE(off + 4);
    if (id === "fmt ") { ch = b.readUInt16LE(off + 10); sr = b.readUInt32LE(off + 12); }
    if (id === "data") { ds = off + 8; dl = sz; break; }
    off += 8 + sz + (sz % 2);
  }
  const n = Math.floor(dl / (2 * ch));
  const a = new Float32Array(n);
  for (let i = 0; i < n; i++) {
    let s = 0;
    for (let c = 0; c < ch; c++) s += b.readInt16LE(ds + (i * ch + c) * 2);
    a[i] = s / ch / 32768;
  }
  return { a, sr };
}

const capW = readWav(process.argv[2]);
const refW = readWav(process.argv[3]);
const cap = capW.a;
const ref = refW.a;
const maxSec = Number(process.argv[4] || 0) || Infinity;
const sr = capW.sr;
if (refW.sr !== sr) {
  console.error("# sample-rate mismatch capture=" + capW.sr + " ref=" + refW.sr);
  process.exit(2);
}
const win = Math.floor(0.5 * sr);
const PROBE = Math.floor(0.2 * sr);

function corr(off: number, t: number, len: number, step = 1): number {
  let n = 0, d1 = 0, d2 = 0;
  for (let i = 0; i < len; i += step) {
    const x = cap[t + i], y = ref[off + i];
    n += x * y; d1 += x * x; d2 += y * y;
  }
  return n / Math.sqrt(d1 * d2 + 1e-12);
}

function fine(t: number, center: number, radius: number, len: number) {
  let best = { off: center, c: -2 };
  const lo = Math.max(0, center - radius);
  const hi = Math.min(ref.length - len, center + radius);
  for (let off = lo; off <= hi; off++) {
    const c = corr(off, t, len, 1);
    if (c > best.c) best = { off, c };
  }
  return best;
}

function globalLocate(t: number) {
  const len = Math.min(PROBE, cap.length - t);
  let best = { off: 0, c: -2 };
  for (let off = 0; off + len < ref.length; off += 16) {
    const c = corr(off, t, len, 4);
    if (c > best.c) best = { off, c };
  }
  return best;
}

function rms(t: number, len: number): number {
  let s = 0;
  for (let i = 0; i < len; i += 8) s += cap[t + i] * cap[t + i];
  return Math.sqrt(s / (len / 8));
}

// 找第一个有声 0.5s 窗
let firstT = 0;
for (let t = 0; t + win <= cap.length; t += win) {
  if (rms(t, win) > 0.01) { firstT = t; break; }
}
const probeOffset = Math.floor(0.05 * sr);
const gl = globalLocate(firstT + probeOffset);
const firstGuess = gl.off - probeOffset;
const firstFine = fine(firstT, firstGuess, 512, win);
let prev = firstFine.off;
console.log("# global locate probe@" + (firstT / sr).toFixed(2) + "s -> " + (gl.off / sr).toFixed(3) + "s corr=" + gl.c.toFixed(3) + " first=" + (prev / sr).toFixed(4) + "s corr=" + firstFine.c.toFixed(3));

let breaks = 0, wraps = 0, windows = 0;
let covStart = prev, covEnd = prev;
const breakRows: string[] = [];

for (let t = 0; t + win <= cap.length && t / sr < maxSec; t += win) {
  if (t < firstT) {
    console.log("t=" + (t / sr).toFixed(1) + "s SILENT");
    continue;
  }
  let best;
  if (t === firstT) {
    best = fine(t, prev, 8, win);
  } else {
    const expect = prev + win;
    best = { off: expect, c: -2 };
    const lo = Math.max(0, expect - 160);
    const hi = Math.min(ref.length - win, expect + 160);
    for (let off = lo; off <= hi; off += 2) {
      const c = corr(off, t, win, 4);
      if (c > best.c) best = { off, c };
    }
    best = fine(t, best.off, 6, win);
    if (best.c < 0.5) {
      let wide = { off: expect, c: -2 };
      const wlo = Math.max(0, expect - 2 * sr);
      const whi = Math.min(ref.length - win, expect + 2 * sr);
      for (let off = wlo; off <= whi; off += 8) {
        const c = corr(off, t, win, 8);
        if (c > wide.c) wide = { off, c };
      }
      wide = fine(t, wide.off, 8, win);
      if (wide.c > best.c) best = wide;
    }
    if (best.c < 0.35) {
      const g2 = globalLocate(t);
      const gf = fine(t, g2.off, 64, win);
      if (gf.c > best.c) best = gf;
    }
  }
  const step = t === firstT ? 0 : best.off - prev;
  const isWrap = t !== firstT && step < -win * 2;
  const isBreak = t !== firstT && !isWrap && Math.abs(step - win) > 1;
  if (isWrap) wraps++;
  if (isBreak) {
    breaks++;
    breakRows.push("BREAK t=" + (t / sr).toFixed(2) + "s src=" + (best.off / sr).toFixed(4) + "s srcMs=" + (best.off / sr * 1000).toFixed(1) + " step=" + step + " corr=" + best.c.toFixed(3));
  }
  console.log("t=" + (t / sr).toFixed(1) + "s src=" + (best.off / sr).toFixed(4) + "s off=" + best.off + " corr=" + best.c.toFixed(3) + " step=" + step + (isWrap ? " WRAP" : ""));
  prev = best.off;
  covEnd = best.off;
  windows++;
}

console.log("# coverage " + (covStart / sr).toFixed(3) + "s.." + ((covEnd + win) / sr).toFixed(3) + "s windows=" + windows);
console.log("# breaks=" + breaks + " wraps=" + wraps);
for (const r of breakRows) console.log(r);