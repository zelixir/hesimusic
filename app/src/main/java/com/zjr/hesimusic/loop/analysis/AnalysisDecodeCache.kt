package com.zjr.hesimusic.loop.analysis

import android.util.Log
import java.io.File

/**
 * 分析解码缓存键:**文件身份 + 目标解码形态 + 解码上限**。
 *
 * - [path]:文件绝对路径(同曲不同路径不共享);
 * - [sizeBytes] / [lastModifiedMs]:文件大小与修改时间,文件被替换/覆盖后不会命中旧 PCM;
 * - [targetSampleRate] / [targetChannels]:目标解码形态([PcmDecoder.decodeMono] 为
 *   "源采样率 + 单声道",采样率 0 表示不重采样);不同目标形态不能混用;
 * - [maxSeconds]:解码时长上限,上限不同的调用语义不同(可能应抛"曲目过长"),不能命中同一份数据。
 */
data class AnalysisDecodeKey(
    val path: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val targetSampleRate: Int,
    val targetChannels: Int,
    val maxSeconds: Int,
)

/**
 * 分析解码缓存开关(与 [ParallelDecodeHooks] 同风格;生产不设置)。
 *
 * 解码一致性对照(真机 instrumented / debug 协议 /debug/pcm-compare)必须绕过缓存,
 * 否则第二次调用会直接命中缓存,测不到真实解码结果。
 */
internal object AnalysisDecodeHooks {

    /** true = [PcmDecoder.decodeMono] 完全绕过缓存(不读/不写)。 */
    @Volatile
    var disableCache: Boolean = false
}

/**
 * 整曲分析用 mono PCM 的进程内缓存(issue 00037)。
 *
 * 背景:结果页改分析参数后"保存并重算"只改阈值/相似度权重,**音频 PCM 不变**。
 * 每次重算都重新解码整首歌要几十秒;这里按 (绝对路径 + 大小 + 修改时间 + 目标采样率/声道 +
 * 解码上限) 缓存解码产物,命中则跳过 MediaExtractor/MediaCodec,直接进入特征/候选阶段。
 *
 * 容量与淘汰:
 * - 上限 = min(heap / 8, 64MB),按**字节数**计(FloatArray = 4 字节/样本);
 * - 访问序 LRU([LinkedHashMap] accessOrder=true),超限从最久未使用的条目开始淘汰;
 * - 单条 PCM 超过上限时不入缓存(仍正常返回解码结果),避免"放进去立刻把别人挤掉"。
 *
 * 一致性:
 * - 命中返回的是**同一份** [MonoPcm.data](不复制、不重采样),后续特征/候选与"重新解码"
 *   路径逐字节一致;
 * - 解码抛异常不写入缓存(失败/取消不会留下脏数据);
 * - 文件替换后 key 变化 → 重新解码。
 */
class AnalysisDecodeCache(
    maxBytes: Long = defaultMaxBytes(),
    private val logger: (String) -> Unit = { message -> Log.d(TAG, message) },
) {

    private class Entry(val pcm: MonoPcm, val bytes: Long)

    /** 容量上限(字节)。 */
    val maxBytes: Long = maxBytes.coerceAtLeast(0L)

    private val lock = Any()

    /** accessOrder=true → 迭代顺序 = 最久未使用 → 最近使用(淘汰从头部开始)。 */
    private val entries = object : LinkedHashMap<AnalysisDecodeKey, Entry>(16, 0.75f, true) {}

    private var bytes = 0L

    /** 当前占用字节数(诊断/测试)。 */
    val usedBytes: Long
        get() = synchronized(lock) { bytes }

    /** 当前缓存条目数(诊断/测试)。 */
    val size: Int
        get() = synchronized(lock) { entries.size }

    /**
     * 计算缓存键;路径不可缓存(content: URI / 不存在的文件)时返回 null,
     * 调用方按"不缓存"处理(仍然正常解码)。
     */
    fun keyFor(
        path: String,
        targetSampleRate: Int,
        targetChannels: Int,
        maxSeconds: Int,
    ): AnalysisDecodeKey? {
        if (path.startsWith("content:")) return null
        val file = File(path)
        if (!file.isFile) return null
        return AnalysisDecodeKey(
            path = file.absolutePath,
            sizeBytes = file.length(),
            lastModifiedMs = file.lastModified(),
            targetSampleRate = targetSampleRate,
            targetChannels = targetChannels,
            maxSeconds = maxSeconds,
        )
    }

    /** 命中返回共享 PCM(带 [MonoPcm.fromCache] 标记);未命中/已淘汰返回 null。 */
    fun get(key: AnalysisDecodeKey): MonoPcm? = synchronized(lock) {
        val entry = entries[key] ?: return@synchronized null
        logger("analysis decode cache hit path=" + key.path + " bytes=" + entry.bytes)
        entry.pcm.asCacheHit()
    }

    /** 写入缓存(已存在则替换并重新计费);超限按 LRU 淘汰到上限以内。 */
    fun put(key: AnalysisDecodeKey, pcm: MonoPcm) {
        val cost = pcm.data.size.toLong() * BYTES_PER_SAMPLE
        if (cost <= 0L) return
        if (cost > maxBytes) {
            logger(
                "analysis decode cache skip path=" + key.path + " bytes=" + cost +
                    " maxBytes=" + maxBytes,
            )
            return
        }
        synchronized(lock) {
            val old = entries.put(key, Entry(pcm, cost))
            if (old != null) bytes -= old.bytes
            bytes += cost
            logger(
                "analysis decode cache store path=" + key.path + " bytes=" + cost +
                    " totalBytes=" + bytes + " entries=" + entries.size,
            )
            val iterator = entries.entries.iterator()
            while (bytes > maxBytes && iterator.hasNext()) {
                val eldest = iterator.next()
                bytes -= eldest.value.bytes
                iterator.remove()
                logger(
                    "analysis decode cache evict path=" + eldest.key.path +
                        " bytes=" + eldest.value.bytes + " totalBytes=" + bytes,
                )
            }
        }
    }

    /**
     * 命中则直接返回缓存 PCM;未命中才执行 [decode] 并写入缓存。
     *
     * [key] 为 null(不可缓存路径 / 缓存被关闭)时等价于直接 [decode]。
     * [decode] 抛异常 → 不写缓存,异常原样上抛(失败/取消不污染缓存)。
     * [onHit] 在命中时回调(用于把解码进度直接推到 100%)。
     */
    suspend fun load(
        key: AnalysisDecodeKey?,
        onHit: (MonoPcm) -> Unit = {},
        decode: suspend () -> MonoPcm,
    ): MonoPcm {
        if (key == null) return decode()
        val cached = get(key)
        if (cached != null) {
            onHit(cached)
            return cached
        }
        logger("analysis decode cache miss path=" + key.path)
        val pcm = decode()
        put(key, pcm)
        return pcm
    }

    /** 清空缓存(测试/诊断用)。 */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            bytes = 0L
        }
    }

    companion object {
        const val TAG = "AnalysisDecodeCache"

        /** FloatArray 每样本字节数。 */
        const val BYTES_PER_SAMPLE = 4L

        /** 容量上限 = heap 的 1/8(reference 默认值)。 */
        const val HEAP_FRACTION = 8L

        /** 容量硬上限 64MB(避免大堆设备把缓存吃太多)。 */
        const val MAX_BYTES_CAP = 64L * 1024L * 1024L

        /** min(heap / 8, 64MB);堆信息不可用时退回 64MB。 */
        fun defaultMaxBytes(): Long {
            val heap = Runtime.getRuntime().maxMemory()
            val fraction = if (heap > 0L) heap / HEAP_FRACTION else MAX_BYTES_CAP
            return minOf(fraction, MAX_BYTES_CAP).coerceAtLeast(0L)
        }
    }
}
