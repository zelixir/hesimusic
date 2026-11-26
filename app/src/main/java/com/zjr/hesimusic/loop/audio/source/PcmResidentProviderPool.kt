package com.zjr.hesimusic.loop.audio.source

import com.zjr.hesimusic.loop.analysis.Pcm16Segment

/**
 * issue 00035:同一文件/格式的常驻解码会话共享池(带引用计数)。
 *
 * prelude/tail/预热/正式源可以共用同一个 native 会话,避免每处 new
 * MediaExtractor+MediaCodec。最后一个使用者 release 时才真正关闭。
 */
object PcmResidentProviderPool {

    private data class Key(
        val path: String,
        val sampleRate: Int,
        val channels: Int,
        val seekPrerollUs: Long,
    )

    private class Entry(val provider: PcmResidentRangeProvider, var refs: Int)

    private val lock = Any()
    private val entries = HashMap<Key, Entry>()

    fun acquire(
        path: String,
        expectedSampleRate: Int,
        expectedChannels: Int,
        logger: (String) -> Unit = {},
        seekPrerollUs: Long = 250_000L,
    ): PcmRangeProvider {
        val key = Key(path, expectedSampleRate, expectedChannels, seekPrerollUs)
        synchronized(lock) {
            val e = entries.getOrPut(key) {
                Entry(
                    PcmResidentRangeProvider(
                        path = path,
                        expectedSampleRate = expectedSampleRate,
                        expectedChannels = expectedChannels,
                        logger = logger,
                        seekPrerollUs = seekPrerollUs,
                    ),
                    0,
                )
            }
            e.refs += 1
            return SharedProvider(key, e.provider)
        }
    }

    private fun release(key: Key, provider: PcmResidentRangeProvider) {
        val remove = synchronized(lock) {
            val e = entries[key] ?: return
            e.refs -= 1
            if (e.refs <= 0) {
                entries.remove(key)
                true
            } else {
                false
            }
        }
        if (remove) provider.release()
    }

    fun resetForTest() {
        val all = synchronized(lock) {
            val v = entries.values.toList()
            entries.clear()
            v
        }
        all.forEach { it.provider.release() }
    }

    private class SharedProvider(
        private val key: Key,
        private val provider: PcmResidentRangeProvider,
    ) : PcmShortRangeProvider, ReleasablePcmRangeProvider {
        override fun decode(startUs: Long, endUs: Long): Pcm16Segment =
            provider.decode(startUs, endUs)

        override fun decodeAllowShort(startUs: Long, endUs: Long): Pcm16Segment =
            provider.decodeAllowShort(startUs, endUs)

        override fun release() {
            PcmResidentProviderPool.release(key, provider)
        }
    }
}
