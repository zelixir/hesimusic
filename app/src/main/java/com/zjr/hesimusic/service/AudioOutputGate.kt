package com.zjr.hesimusic.service

/**
 * 进程级"同一时刻只允许一路 sink 出声"的仲裁(issue 00035)。
 *
 * 为什么需要它:
 * - 分析页的**预览播放器**与**主播放器**各有自己的 ExoPlayer/AudioSink;
 * - 主播放的暂停由 UI 交接(#107 [com.zjr.hesimusic.ui.loop.PreviewMainPlaybackHold])驱动,
 *   任何一次漏停/迟到恢复(MediaController 未连接、restore、音频焦点、外部 play 命令)
 *   都会让两路同时出声 —— 用户听到的就是"两条播放线程 / 同一个音播两次";
 * - 预览在换源(SOURCE↔M3′)、切候选、接缝检查时会重建 player 或重装数据源,旧 sink 与
 *   新 sink 在时间上也可能重叠;
 * - 旧 ViewModel / 旧 page 的 PreviewPlayer 没释放时,更是两路**预览**同时出声。
 *
 * 唯一规则(**最后起播者拥有出声权**):
 * - 任一路"要出声"时先 [claimMain] / [claimPreview] 抢占领地;
 * - 抢占领地时,另一个属主若可能正在出声,会被**先停掉**(回调由属主自己执行 pause);
 *   预览侧会停掉**除自己以外的所有预览实例**(旧实例没释放也逃不掉);
 * - [releaseMain] / [releasePreview] 只允许属主自己释放,非属主调用不会清空领地;
 * - 纯状态 + 回调,不做任何 Android 调用,可直接在 JVM 单测里验证互斥。
 *
 * 与 [com.zjr.hesimusic.loop.audio.source.LoopSourcePauseGate] 的区别:
 * 那个闸门控制的是**数据源读不读**(省解码),这里是**sink 出不出声**(防双路)。
 * 两者不能互相替代:共享的读闸门关掉只会让两路都静音,并不能保证只有一路在写 AudioTrack。
 */
object AudioOutputGate {

    /** 出声属主。同一时刻最多一个。 */
    enum class Owner {
        MAIN,
        PREVIEW,
    }

    private val lock = Any()

    /** 当前有出声权的属主;null = 没有人在出声。 */
    @Volatile
    var owner: Owner? = null
        private set

    /** 主播放被预览抢占时的回调(MusicService 注册:暂停主播放)。 */
    private var mainPreempt: (() -> Unit)? = null

    /** 预览实例 -> 被别的属主抢占时的回调(PreviewPlayer 注册:暂停自己)。 */
    private val previewPreempts = LinkedHashMap<Any, () -> Unit>()

    /**
     * 当前拥有出声权的预览实例 token。
     *
     * 只有它自己能 [releasePreview];别的预览实例(旧 ViewModel/还没释放的页面)调用释放
     * 不能把领地清空 —— 否则新预览正在播、旧预览一 release 就顺手把主播放放进来。
     */
    private var previewOwner: Any? = null

    fun registerMain(onPreempted: () -> Unit) {
        synchronized(lock) { mainPreempt = onPreempted }
    }

    fun unregisterMain() {
        synchronized(lock) { mainPreempt = null }
    }

    /** 注册一个预览实例。同一个 token 重复注册覆盖旧回调(幂等)。 */
    fun registerPreview(token: Any, onPreempted: () -> Unit) {
        synchronized(lock) { previewPreempts[token] = onPreempted }
    }

    /**
     * 注销预览实例(真正 release 时调用)。
     *
     * 若它是当前属主,领地一并释放:页面都销毁了,不能继续占着出声权让主播放永远起不来。
     */
    fun unregisterPreview(token: Any) {
        synchronized(lock) {
            previewPreempts.remove(token)
            if (owner == Owner.PREVIEW && previewOwner === token) {
                owner = null
                previewOwner = null
            }
        }
    }

    /**
     * 主播放开始出声:占领地。若预览在出声,先回调它自 pause。
     *
     * @return 抢占前的属主(null = 之前没有人在出声;MAIN = 重复声明;PREVIEW = 抢了预览)
     */
    fun claimMain(): Owner? {
        val callbacks = ArrayList<() -> Unit>(previewPreempts.size)
        val previous: Owner?
        synchronized(lock) {
            previous = owner
            if (previous == Owner.MAIN) return previous
            owner = Owner.MAIN
            previewOwner = null
            // 除了"本来就是我"之外都通知:如果之前是 null 但预览其实在出声
            // (比如错过了归主声明),也必须把它停掉。回调自身会判断是否真的在播。
            if (previous != Owner.MAIN) callbacks.addAll(previewPreempts.values)
        }
        callbacks.forEach { invokeSafely(it) }
        // 回调只是 pause;被抢占方 AudioTrack 里已提交的音频要立刻 flush,
        // 否则它会继续播完,与新的属主重叠(issue 00035 的 ~100ms 叠加)。
        runCatching { GateFlushTargets.flushPreview(null) }
        return previous
    }

    /**
     * 预览开始出声:占领地。若主播放或**其它预览实例**在出声,先回调它们自 pause。
     *
     * @param token 调用方预览实例(不会被自己抢占回调打到)
     * @return 抢占前的属主
     */
    fun claimPreview(token: Any): Owner? {
        val callbacks = ArrayList<() -> Unit>(previewPreempts.size + 1)
        val previous: Owner?
        synchronized(lock) {
            previous = owner
            owner = Owner.PREVIEW
            previewOwner = token
            // 同 claimMain:previously null 也通知 —— 主播放可能在闸门没记录时就在响
            // (restore/监听建立前已起播),漏掉这一下就是"预览 + 主播放两路同时出声"。
            // 回调自身会判断是否真的在播,空闲时是 no-op。
            if (previous != Owner.PREVIEW) mainPreempt?.let { callbacks.add(it) }
            // 其它预览实例(旧页面/旧 ViewModel)若还注册着,一律停掉:预览之间也必须互斥。
            previewPreempts.forEach { (registered, callback) ->
                if (registered !== token) callbacks.add(callback)
            }
        }
        callbacks.forEach { invokeSafely(it) }
        return previous
    }

    /** 当前领地是否属于这个预览实例(用于 play 前判断是否需要 claim)。 */
    fun isOwnedBy(token: Any): Boolean = synchronized(lock) {
        owner == Owner.PREVIEW && previewOwner === token
    }

    /** 主播放确认不再出声(暂停/播完)时释放领地;非属主调用是 no-op。 */
    fun releaseMain() {
        synchronized(lock) {
            if (owner == Owner.MAIN) owner = null
        }
    }

    /** 预览确认不再出声(暂停/播完/release)时释放领地;非属主调用是 no-op。 */
    fun releasePreview(token: Any) {
        synchronized(lock) {
            if (owner == Owner.PREVIEW && previewOwner === token) {
                owner = null
                previewOwner = null
            }
        }
    }

    /** 单测隔离用:清空属主/回调(生产只在进程退出语义下使用)。 */
    fun reset() {
        synchronized(lock) {
            owner = null
            previewOwner = null
            mainPreempt = null
            previewPreempts.clear()
        }
    }

    /** 回调异常不能把闸门拖垮:属主可能已经被 release,或暂停时抛异常。 */
    private fun invokeSafely(callback: () -> Unit) {
        try {
            callback()
        } catch (_: Throwable) {
            // 忽略:闸门状态已经更新,失败的属主下一次 claim/release 会自愈。
        }
    }
}
