package com.zjr.hesimusic.debug;

import android.content.Context;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;

import com.zjr.hesimusic.loop.audio.AudioSinkRegistry;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * issue 00035 后续：AudioTrack 层实时账本（仅 debug，**只观测**）。
 *
 * 为什么需要它：写入前 PCM 已排除"内容重复"（Dup=0、回声探针无峰）。若用户仍听到
 * "同一段错开约 100ms 叠加几秒"，剩下的可能只在更底层：
 *   H1 两个 AudioTrack 同时存活 → 系统混音出两路（各自 PCM 都不重复，互相关看不到）；
 *   H2 同一个 AudioTrack 被两个写入者喂 → 写率≈2×播放头，backlog 打满；
 *   H3 设备实际播放速率 ≠ 1.0（播放头/时间戳 RTP 偏离）。
 *
 * 经 media3 {@link DefaultAudioSink.AudioTrackProvider} 拿到**真实** AudioTrack 引用
 * （创建仍走 DEFAULT，参数/行为不变），每 100ms 只读采样：
 * - 每实例：getPlaybackHeadPosition / getTimestamp / getUnderrunCount / getPlayState；
 * - 每实例写入账本：AudioSinkRegistry.totalFrames() 增量（正常只有一条 track 时即该 track 的写入）；
 * - RTP_head = Δ播放头帧 / Δ墙钟 / sampleRate；RTP_ts = Δtimestamp.framePosition/Δtimestamp.nanoTime/sampleRate；
 * - backlogMs = (写入帧 - 播放头帧) / sampleRate；
 * - writeRatio = 写入帧/秒 ÷ 播放头帧/秒（1.0 正常；≈2 = 两个写入者喂同一条 track）。
 *
 * 判据：
 * - alive≥2 或 overlapMs>0：H1 成立（即便系统账本采样时只看到 1 个 active player）；
 * - writeRatio≥1.5 连续 3 次、或 backlog≥80% buffer：H2；
 * - |RTP-1|≥0.01 连续 0.5s：H3。
 */
@UnstableApi
public final class AudioTrackProbe implements DefaultAudioSink.AudioTrackProvider {

    public static final AudioTrackProbe INSTANCE = new AudioTrackProbe();
    private static final String TAG = "AudioTrackProbe";
    private static final long SAMPLE_MS = 100L;
    private static final long WINDOW_MS = 1000L;
    private static final int MAX_TRACKS = 6;
    private static final int MAX_HISTORY = 8;

    private static final class Sample {
        final long atMs;
        final long head;
        final long tsFrame;
        final long tsNano;

        Sample(long atMs, long head, long tsFrame, long tsNano) {
            this.atMs = atMs;
            this.head = head;
            this.tsFrame = tsFrame;
            this.tsNano = tsNano;
        }
    }

    private static final class TrackStat {
        final int id;
        final long createdAtMs;
        final int sampleRate;
        final int channels;
        final int bufferSize;
        final String candidateAtCreate;
        AudioTrack track;
        boolean dead;
        long lastHead = -1L;
        long lastHeadAtMs;
        long underrunBase = -1L;
        long lastUnderrun = -1L;
        int playState = AudioTrack.PLAYSTATE_STOPPED;
        long writtenBase;
        long headBase;
        long resets;
        long aliveMs;
        long maxAliveMs;
        long writtenFrames;
        double headRate = Double.NaN;
        double tsRate = Double.NaN;
        long backlogMs;
        final ArrayDeque<Sample> samples = new ArrayDeque<>();

        TrackStat(int id, long createdAtMs, int sampleRate, int channels, int bufferSize, String candidateAtCreate) {
            this.id = id;
            this.createdAtMs = createdAtMs;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.bufferSize = bufferSize;
            this.candidateAtCreate = candidateAtCreate;
            this.lastHeadAtMs = createdAtMs;
        }

        long bufferMs() {
            if (sampleRate <= 0 || channels <= 0 || bufferSize <= 0) return 0L;
            return bufferSize / ((long) channels * 2L) * 1000L / sampleRate;
        }
    }

    private final Object lock = new Object();
    private final ArrayList<TrackStat> tracks = new ArrayList<>();
    private final ArrayDeque<String> events = new ArrayDeque<>();
    private final ArrayDeque<String> sessionHistory = new ArrayDeque<>();

    private TrackStat current;
    private int nextId = 0;
    private int candidateIndex = -1;
    private long candidateA = -1L;
    private long candidateB = -1L;
    private String candidateMode = "-";

    private long sessionStartMs = 0L;
    private int sessionTracks = 0;
    private int sessionMaxAlive = 0;
    private long sessionOverlapMs = 0L;
    private double sessionMaxRatio = 1.0;
    private double sessionMaxRtpDev = 0.0;
    private int sessionAlerts = 0;

    private long lastWriteFrames = -1L;
    private long lastWriteAtMs = 0L;
    private double writeFps = 0.0;
    private long lastTotalFrames = 0L;
    private int maxConcurrent = 0;
    private long overlapMs = 0L;
    private String lastOverlapIds = "-";
    private int aliveTracks = 0;
    private long backlogMs = 0L;
    private long bufferMs = 0L;
    private double writeRatio = Double.NaN;
    private double rtpHead = Double.NaN;
    private double rtpTs = Double.NaN;

    private int ratioHighStreak = 0;
    private int backlogHighStreak = 0;
    private int rtpDevStreak = 0;
    private final LinkedHashMap<String, Boolean> alertActive = new LinkedHashMap<>();
    private String alertText = "";
    private long lastSummaryAtMs = 0L;

    private AudioTrackProbe() {
        Thread t = new Thread(this::samplerLoop, "audio-track-probe");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------ media3 挂钩

    @Override
    public AudioTrack getAudioTrack(
            AudioSink.AudioTrackConfig config,
            AudioAttributes audioAttributes,
            int streamType,
            Context context) {
        // 创建仍走 media3 默认实现：采样率/声道/buffer/worker 全部不变，只留引用做只读采样。
        AudioTrack track = DefaultAudioSink.AudioTrackProvider.DEFAULT
                .getAudioTrack(config, audioAttributes, streamType, context);
        try {
            int channels = Integer.bitCount(config.channelConfig);
            if (channels <= 0) channels = 2;
            synchronized (lock) {
                nextId += 1;
                TrackStat stat = new TrackStat(nextId, SystemClock.elapsedRealtime(),
                        config.sampleRate, channels, config.bufferSize, candidateLabel());
                stat.track = track;
                stat.writtenBase = readTotalFrames();
                tracks.add(stat);
                while (tracks.size() > MAX_TRACKS) tracks.remove(0);
                current = stat;
                sessionTracks += 1;
                addEventLocked("track#" + stat.id + " create " + candidateLabel()
                        + " " + config.sampleRate + "Hz/" + channels + "ch buf=" + config.bufferSize);
                Log.i(TAG, "track#" + stat.id + " create cand=" + candidateLabel()
                        + " sr=" + config.sampleRate + " ch=" + channels + " buf=" + config.bufferSize
                        + " total=" + sessionTracks);
            }
        } catch (Throwable t) {
            Log.w(TAG, "probe attach failed", t);
        }
        return track;
    }

    // ------------------------------------------------------------ 候选上下文

    /** 面板每 300ms 调一次；候选变化时把上一段摘要压入历史并重置本段统计。 */
    public void setContext(int candidateIndex, long aMs, long bMs, String mode) {
        synchronized (lock) {
            if (this.candidateIndex == candidateIndex) {
                candidateA = aMs;
                candidateB = bMs;
                candidateMode = mode;
                return;
            }
            if (this.candidateIndex >= 0) closeSessionLocked();
            this.candidateIndex = candidateIndex;
            candidateA = aMs;
            candidateB = bMs;
            candidateMode = mode;
            sessionStartMs = SystemClock.elapsedRealtime();
            sessionTracks = 0;
            sessionMaxAlive = 0;
            sessionOverlapMs = 0L;
            sessionMaxRatio = 1.0;
            sessionMaxRtpDev = 0.0;
            sessionAlerts = 0;
            maxConcurrent = 0;
            overlapMs = 0L;
            ratioHighStreak = 0;
            backlogHighStreak = 0;
            rtpDevStreak = 0;
            alertActive.clear();
            Log.i(TAG, "candidate=" + candidateLabel() + " A=" + aMs + "ms B=" + bMs + "ms mode=" + mode);
        }
    }

    private void closeSessionLocked() {
        if (sessionStartMs == 0L) return;
        long dur = SystemClock.elapsedRealtime() - sessionStartMs;
        String row = candidateLabel()
                + " dur=" + (dur / 1000L) + "s tracks=" + sessionTracks
                + " maxAlive=" + sessionMaxAlive
                + " overlap=" + sessionOverlapMs + "ms"
                + " maxRatio=" + fmt(sessionMaxRatio)
                + " maxRtpDev=" + fmt(sessionMaxRtpDev)
                + " alerts=" + sessionAlerts;
        sessionHistory.addLast(row);
        while (sessionHistory.size() > MAX_HISTORY) sessionHistory.removeFirst();
        Log.i(TAG, "candidate summary " + row);
    }

    private String candidateLabel() {
        if (candidateIndex < 0) return "cand?";
        return "cand#" + (candidateIndex + 1);
    }

    private void addEventLocked(String text) {
        events.addLast((SystemClock.elapsedRealtime() / 1000L) + "s " + text);
        while (events.size() > 10) events.removeFirst();
    }

    // ------------------------------------------------------------ 100ms 采样

    private void samplerLoop() {
        while (true) {
            try {
                Thread.sleep(SAMPLE_MS);
            } catch (InterruptedException e) {
                return;
            }
            try {
                sampleOnce();
            } catch (Throwable t) {
                Log.w(TAG, "sample failed", t);
            }
        }
    }

    private void sampleOnce() {
        long now = SystemClock.elapsedRealtime();
        long totalFrames = readTotalFrames();
        // key = 稳定告警标识；display = 当前数值（两者分开，避免数值变化被误当成"新告警"）。
        List<String> activeKeys = new ArrayList<>();
        LinkedHashMap<String, String> activeDisplay = new LinkedHashMap<>();
        synchronized (lock) {
            if (lastWriteFrames < 0L) {
                lastWriteFrames = totalFrames;
                lastWriteAtMs = now;
            } else if (totalFrames < lastWriteFrames) {
                // 预览 sink 释放/换实例会让"注册 sink 累计帧"回退：重定基，不产生负写率。
                lastWriteFrames = totalFrames;
                lastWriteAtMs = now;
            } else if (now - lastWriteAtMs >= 200L) {
                double inst = (totalFrames - lastWriteFrames) * 1000.0 / (now - lastWriteAtMs);
                writeFps = writeFps <= 0.0 ? inst : writeFps * 0.6 + inst * 0.4;
                lastWriteFrames = totalFrames;
                lastWriteAtMs = now;
            }
            lastTotalFrames = totalFrames;

            aliveTracks = 0;
            TrackStat primary = null;
            for (TrackStat stat : tracks) {
                if (stat.dead) continue;
                if (sampleTrackLocked(stat, now, totalFrames)) {
                    aliveTracks += 1;
                    if (primary == null) primary = stat;
                }
            }
            if (aliveTracks > maxConcurrent) maxConcurrent = aliveTracks;
            if (aliveTracks > sessionMaxAlive) sessionMaxAlive = aliveTracks;

            if (aliveTracks >= 2) {
                overlapMs += SAMPLE_MS;
                sessionOverlapMs += SAMPLE_MS;
                StringBuilder ids = new StringBuilder();
                for (TrackStat stat : tracks) {
                    if (stat.dead || stat.playState != AudioTrack.PLAYSTATE_PLAYING) continue;
                    if (ids.length() > 0) ids.append('+');
                    ids.append('#').append(stat.id);
                }
                lastOverlapIds = ids.length() == 0 ? "-" : ids.toString();
                activeKeys.add("overlap");
                activeDisplay.put("overlap", "双track " + lastOverlapIds + " 重叠" + overlapMs + "ms");
            }

            if (primary != null) {
                bufferMs = primary.bufferMs();
                backlogMs = primary.backlogMs;
                rtpHead = primary.headRate;
                rtpTs = primary.tsRate;
                double headFps = Double.isNaN(primary.headRate) ? 0.0 : primary.headRate * primary.sampleRate;
                // 只在该实例是唯一 alive track 时比较写/播速率；两条 track 时写率是合计，比较无意义。
                writeRatio = (aliveTracks == 1 && headFps > 5.0 && writeFps > 0.0)
                        ? writeFps / headFps : Double.NaN;
                boolean playing = primary.playState == AudioTrack.PLAYSTATE_PLAYING;
                double rtpDev = Double.isNaN(primary.headRate) ? 0.0 : Math.abs(primary.headRate - 1.0);
                if (!Double.isNaN(primary.tsRate)) rtpDev = Math.max(rtpDev, Math.abs(primary.tsRate - 1.0));
                if (playing && rtpDev > sessionMaxRtpDev) sessionMaxRtpDev = rtpDev;

                boolean ratioHigh = !Double.isNaN(writeRatio) && writeRatio >= 1.5;
                ratioHighStreak = ratioHigh ? ratioHighStreak + 1 : 0;
                if (ratioHighStreak >= 3) {
                    activeKeys.add("writeRatio");
                    activeDisplay.put("writeRatio", "写率=" + fmt(writeRatio) + "×(≈两个写入者)");
                    if (writeRatio > sessionMaxRatio) sessionMaxRatio = writeRatio;
                }
                boolean backlogHigh = bufferMs > 0 && backlogMs >= bufferMs * 8L / 10L;
                backlogHighStreak = backlogHigh ? backlogHighStreak + 1 : 0;
                if (backlogHighStreak >= 3) {
                    activeKeys.add("backlog");
                    activeDisplay.put("backlog", "backlog=" + backlogMs + "/" + bufferMs + "ms");
                }

                boolean rtpDevHigh = playing && rtpDev >= 0.01;
                rtpDevStreak = rtpDevHigh ? rtpDevStreak + 1 : 0;
                if (rtpDevStreak >= 5) {
                    activeKeys.add("rtp");
                    activeDisplay.put("rtp", "RTP≠1 head=" + fmt(rtpHead) + " ts=" + fmt(rtpTs));
                }
            } else {
                bufferMs = 0L;
                backlogMs = 0L;
                writeRatio = Double.NaN;
                ratioHighStreak = 0;
                backlogHighStreak = 0;
                rtpDevStreak = 0;
            }

            // 只在"出现/消失"时计数与打日志，避免 100ms 采样把告警计数放大。
            alertText = String.join("; ", activeDisplay.values());
            java.util.HashSet<String> nowActive = new java.util.HashSet<>(activeKeys);
            for (String key : new ArrayList<>(alertActive.keySet())) {
                if (!nowActive.contains(key)) alertActive.remove(key);
            }
            for (String key : nowActive) {
                if (!alertActive.containsKey(key)) {
                    alertActive.put(key, Boolean.TRUE);
                    sessionAlerts += 1;
                    Log.w(TAG, "ALERT " + key + " " + candidateLabel()
                            + " alive=" + aliveTracks + " max=" + maxConcurrent
                            + " ratio=" + fmt(writeRatio) + " backlog=" + backlogMs + "/" + bufferMs
                            + " rtp=" + fmt(rtpHead) + "/" + fmt(rtpTs));
                }
            }

            if (now - lastSummaryAtMs >= 1000L) {
                lastSummaryAtMs = now;
                TrackStat p = current;
                if (p != null && !p.dead) {
                    Log.i(TAG, candidateLabel()
                            + " track#" + p.id + " " + p.sampleRate + "Hz"
                            + " head=" + fmt(p.headRate) + " ts=" + fmt(p.tsRate)
                            + " write=" + fmt(writeFps) + "fps ratio=" + fmt(writeRatio)
                            + " backlog=" + backlogMs + "/" + bufferMs + "ms"
                            + " alive=" + aliveTracks + " max=" + maxConcurrent
                            + " overlap=" + overlapMs + "ms"
                            + " underrun=" + (p.lastUnderrun < 0 ? -1 : p.lastUnderrun - p.underrunBase)
                            + " resets=" + p.resets);
                }
            }
        }
    }

    /** @return 本次采样该 track 是否在真实出声（PLAYING 且播放头 400ms 内推进过）。 */
    private boolean sampleTrackLocked(TrackStat stat, long now, long totalFrames) {
        if (stat.track == null) {
            stat.dead = true;
            return false;
        }
        long head;
        long tsFrame = -1L;
        long tsNano = -1L;
        int playState;
        long underrun;
        try {
            if (stat.track.getState() != AudioTrack.STATE_INITIALIZED) {
                stat.dead = true;
                return false;
            }
            head = stat.track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
            playState = stat.track.getPlayState();
            underrun = stat.track.getUnderrunCount();
            AudioTimestamp ts = new AudioTimestamp();
            if (stat.track.getTimestamp(ts)) {
                tsFrame = ts.framePosition;
                tsNano = ts.nanoTime;
            }
        } catch (Throwable t) {
            stat.dead = true;
            return false;
        }
        stat.playState = playState;
        if (stat.underrunBase < 0L) stat.underrunBase = underrun;
        stat.lastUnderrun = underrun;
        // 写入账本只归属"当前 track"；旧 track 冻结写入量（不再有新数据写进去），
        // 否则它的 backlog 会把新 track 的写入也算到自己头上。
        if (stat == current) {
            if (totalFrames < stat.writtenBase) {
                // 注册 sink 集合变化（旧预览被释放）导致累计帧回退：重定基，避免 backlog 假满。
                stat.writtenBase = totalFrames;
                stat.headBase = stat.lastHead >= 0L ? stat.lastHead : head;
            }
            stat.writtenFrames = Math.max(0L, totalFrames - stat.writtenBase);
        }

        // flush/stop 会把播放头打回 0：账本同步重定基，避免 backlog 假高。
        if (stat.lastHead >= 0L && head + 1000L < stat.lastHead) {
            stat.resets += 1L;
            stat.writtenBase = totalFrames;
            stat.headBase = head;
            stat.samples.clear();
        }
        if (head != stat.lastHead) stat.lastHeadAtMs = now;
        stat.lastHead = head;
        stat.samples.addLast(new Sample(now, head, tsFrame, tsNano));
        while (!stat.samples.isEmpty() && now - stat.samples.peekFirst().atMs > WINDOW_MS + 200L) {
            stat.samples.removeFirst();
        }

        Sample oldest = stat.samples.peekFirst();
        long dt = oldest == null ? 0L : now - oldest.atMs;
        if (oldest != null && dt >= 300L && stat.sampleRate > 0) {
            stat.headRate = (head - oldest.head) * 1000.0 / dt / stat.sampleRate;
            if (oldest.tsFrame >= 0L && tsFrame >= oldest.tsFrame && tsNano > oldest.tsNano) {
                stat.tsRate = (tsFrame - oldest.tsFrame) * 1e9 / (tsNano - oldest.tsNano) / stat.sampleRate;
            } else {
                stat.tsRate = Double.NaN;
            }
            long consumed = head - stat.headBase;
            long queued = stat.writtenFrames - consumed;
            stat.backlogMs = Math.max(0L, queued) * 1000L / stat.sampleRate;
        }
        boolean alive = playState == AudioTrack.PLAYSTATE_PLAYING
                && now - stat.lastHeadAtMs <= 400L
                && now - stat.createdAtMs >= 0L;
        if (alive) {
            stat.aliveMs += SAMPLE_MS;
            if (stat.aliveMs > stat.maxAliveMs) stat.maxAliveMs = stat.aliveMs;
        }
        return alive;
    }

    private long readTotalFrames() {
        try {
            return AudioSinkRegistry.INSTANCE.totalFrames();
        } catch (Throwable t) {
            return lastTotalFrames;
        }
    }

    // ------------------------------------------------------------ 快照

    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        List<String> eventList;
        List<String> historyList;
        synchronized (lock) {
            for (TrackStat stat : tracks) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", stat.id);
                row.put("cand", stat.candidateAtCreate);
                row.put("sr", stat.sampleRate);
                row.put("ch", stat.channels);
                row.put("bufMs", stat.bufferMs());
                row.put("state", stateName(stat.playState));
                row.put("dead", stat.dead);
                row.put("headSec", stat.lastHead / (double) Math.max(1, stat.sampleRate));
                row.put("rtpHead", Double.isNaN(stat.headRate) ? -1.0 : stat.headRate);
                row.put("rtpTs", Double.isNaN(stat.tsRate) ? -1.0 : stat.tsRate);
                row.put("writtenMs", stat.writtenFrames * 1000L / Math.max(1, stat.sampleRate));
                row.put("backlogMs", stat.backlogMs);
                row.put("aliveMs", stat.aliveMs);
                row.put("underrun", stat.lastUnderrun < 0 ? -1L : stat.lastUnderrun - stat.underrunBase);
                row.put("resets", stat.resets);
                rows.add(row);
            }
            eventList = new ArrayList<>(events);
            historyList = new ArrayList<>(sessionHistory);
            out.put("enabled", true);
            out.put("uid", Process.myUid());
            out.put("tracksCreated", sessionTracks);
            out.put("tracksTotal", tracks.size());
            out.put("alive", aliveTracks);
            out.put("maxConcurrent", maxConcurrent);
            out.put("overlapMs", overlapMs);
            out.put("overlapIds", lastOverlapIds);
            out.put("writeFps", writeFps);
            out.put("headFps", (current != null && !current.dead) ? current.headRate * current.sampleRate : -1.0);
            out.put("writeRatio", Double.isNaN(writeRatio) ? -1.0 : writeRatio);
            out.put("backlogMs", backlogMs);
            out.put("bufferMs", bufferMs);
            out.put("rtpHead", Double.isNaN(rtpHead) ? -1.0 : rtpHead);
            out.put("rtpTs", Double.isNaN(rtpTs) ? -1.0 : rtpTs);
            out.put("candidate", candidateLabel());
            out.put("candidateA", candidateA);
            out.put("candidateB", candidateB);
            out.put("mode", candidateMode);
            out.put("alert", alertText);
            out.put("events", eventList);
            out.put("history", historyList);
            out.put("tracks", rows);
        }
        return out;
    }

    private static String stateName(int state) {
        if (state == AudioTrack.PLAYSTATE_PLAYING) return "playing";
        if (state == AudioTrack.PLAYSTATE_PAUSED) return "paused";
        if (state == AudioTrack.PLAYSTATE_STOPPED) return "stopped";
        return "state:" + state;
    }

    private static String fmt(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "nan";
        return String.format(Locale.US, "%.3f", v);
    }
}
