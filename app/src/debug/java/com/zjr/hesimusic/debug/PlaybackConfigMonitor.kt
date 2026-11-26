package com.zjr.hesimusic.debug

import android.content.Context
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * issue 00035:系统账本(audioserver)真值。只读公开 API,不反射。
 * 每 200ms 刷新 activePlayerCount;state 从公开 toString() 解析(解析不到记 unknown)。
 */
object PlaybackConfigMonitor {

    private const val TAG = "LoopPlaybackConfig"
    private const val REFRESH_MS = 200L
    private val lock = Any()
    private var started = false
    private var audioManager: AudioManager? = null
    private var handler: Handler? = null
    private var entries: List<Map<String, Any?>> = emptyList()
    private var activeCount = 0
    private var maxActive = 0
    private var lastLogged = -1

    private val callback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            update(configs.orEmpty())
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val am = audioManager
            if (am != null) runCatching { am.activePlaybackConfigurations }.getOrNull()?.let { update(it) }
            handler?.postDelayed(this, REFRESH_MS)
        }
    }

    fun start(context: Context) {
        synchronized(lock) {
            if (started) return
            started = true
            val am = context.getSystemService(AudioManager::class.java) ?: return
            audioManager = am
            val h = Handler(Looper.getMainLooper())
            handler = h
            runCatching { am.registerAudioPlaybackCallback(callback, h) }
            h.post(tick)
        }
    }

    fun snapshot(): Map<String, Any?> = synchronized(lock) {
        linkedMapOf(
            "activePlayerCount" to activeCount,
            "maxActivePlayers" to maxActive,
            "configCount" to entries.size,
            "configs" to entries,
        )
    }

    private fun update(configs: List<AudioPlaybackConfiguration>) {
        val mapped = configs.map { cfg ->
            val raw = runCatching { cfg.toString() }.getOrDefault("")
            val state = Regex("state[=:]\\s*([A-Za-z_]+)").find(raw)?.groupValues?.get(1) ?: "unknown"
            val piid = Regex("piid[=:]\\s*(-?\\d+)").find(raw)?.groupValues?.get(1) ?: cfg.hashCode().toString()
            val attrs = cfg.audioAttributes
            linkedMapOf<String, Any?>(
                "piid" to piid,
                "state" to state,
                "usage" to attrs.usage,
                "contentType" to attrs.contentType,
                "raw" to raw,
            )
        }
        val active = mapped.count { it["state"] == "started" }
        synchronized(lock) {
            entries = mapped
            activeCount = active
            if (active > maxActive) maxActive = active
            if (active != lastLogged) {
                lastLogged = active
                runCatching { Log.i(TAG, "system players active=" + active + " max=" + maxActive) }
            }
        }
    }
}
