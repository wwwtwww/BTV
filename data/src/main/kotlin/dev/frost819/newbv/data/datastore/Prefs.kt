@file:Suppress("UNCHECKED_CAST")

package dev.frost819.newbv.data.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/**
 * 偏好设置委托。
 *
 * 提供三级读写机制，兼顾性能与持久化：
 * 1. 内存缓存：[flow]（[MutableStateFlow]），读操作直接命中内存，同步无锁。
 * 2. 写：立即更新内存（UI 瞬间响应），再异步写 DataStore（不阻塞 UI）。
 * 3. 初始化：[Prefs.init] 阻塞读取 DataStore 首帧数据填充内存，之后长连接 collect 同步。
 *
 * 支持两种委托工厂：
 * - 基本类型（String/Int/Boolean/Float/Long）：直接存储。
 * - 对象类型（Enum/Date/列表等）：通过 [save]/[restore] 映射到基本类型。
 *
 * @param T 业务层类型（如枚举、Date）。
 * @param P DataStore 持久化类型（String/Int/Boolean/Float/Long）。
 * @param key DataStore 键。
 * @param defaultValue 默认值（业务类型）。
 * @param save 业务类型 → 持久化类型 转换函数，默认直接强转。
 * @param restore 持久化类型 → 业务类型 转换函数，默认直接强转。
 */
class PrefDelegate<T, P>(
    private val key: Preferences.Key<P>,
    private val defaultValue: T,
    private val save: (T) -> P = { it as P },
    private val restore: (P) -> T = { it as T },
) : ReadWriteProperty<Any?, T> {
    /** 内存缓存流，初始值为默认值的持久化形式。 */
    internal val flow: MutableStateFlow<Any?> = MutableStateFlow(save(defaultValue))

    /**
     * 读取当前值。
     *
     * 直接读内存缓存，若无持久化值则返回 [defaultValue]。
     */
    override fun getValue(
        thisRef: Any?,
        property: KProperty<*>,
    ): T {
        val rawValue = flow.value as? P
        return if (rawValue != null) restore(rawValue) else defaultValue
    }

    /**
     * 写入新值。
     *
     * 1. 立即更新内存缓存，UI 瞬间响应。
     * 2. 异步写入 DataStore，不阻塞调用方。
     */
    override fun setValue(
        thisRef: Any?,
        property: KProperty<*>,
        value: T,
    ) {
        val persistValue = save(value)
        flow.value = persistValue
        val dataStore = Prefs.dataStore
        Prefs.launchPersist {
            dataStore.edit { prefs -> prefs[key] = persistValue }
        }
    }

    /** 重置内存缓存为默认值的持久化形式（用于 [Prefs.clear]）。 */
    internal fun resetToDefault() {
        flow.value = save(defaultValue)
    }
}

/**
 * 偏好设置管理器。
 *
 * 集中管理全部应用偏好项，通过 [PrefDelegate] 暴露读写属性。
 * 使用前必须在 Application.onCreate 调用 [init] 完成内存缓存初始化。
 *
 * 设计要点：
 * - [dataStore] 由 Hilt 注入（见 di 模块的 DataStoreModule）。
 * - 读操作同步无锁（命中内存），写操作异步持久化。
 * - [init] 阻塞读取首帧 DataStore 数据，再启动 collect 保持内存与磁盘同步。
 * - [init] 自动检查并生成 buvid / buvid3（若缺失）。
 *
 * 已删除（相对原版 BV）的偏好项：
 * - bili 侧代理设置（`enableProxy`/`proxyHttpServer`/`proxyGRPCServer`）未实现，字段已移除
 * - 播放器类型：`playerType`（仅 Media3，无需选择）
 * - FPS 显示：`showFps`（调试用，非用户功能）
 *
 * 使用示例：
 * ```
 * Prefs.init(dataStore)      // Application.onCreate
 * val isLogin = Prefs.isLogin // 任意位置读取
 * Prefs.isLogin = true        // 任意位置写入
 * ```
 *
 * @see PrefDelegate
 * @see PrefKeys
 * @see BuvidGenerator
 */
object Prefs {
    /** 持久化写入的协程作用域，使用 IO 调度器 + SupervisorJob（单次失败不影响后续）。 */
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /** 所有委托的内存缓存流映射表，由 [registerDelegate] 填充。 */
    private val delegateMap = ConcurrentHashMap<Preferences.Key<*>, PrefDelegate<*, *>>()

    /** DataStore 实例，由 [init] 注入。 */
    @Volatile
    private var dataStoreRef: DataStore<Preferences>? = null

    /** DataStore 实例（仅供 [PrefDelegate] 内部异步写入使用）。 */
    internal val dataStore: DataStore<Preferences>
        get() = dataStoreRef ?: error("Prefs 未初始化，请先调用 Prefs.init(dataStore)")

    /** 初始化状态标志，防止重复初始化。 */
    @Volatile
    private var initialized = false

    /** 所有偏好写入共享一个 FIFO 队列，避免 Windows 下多个 edit 同时替换临时文件。 */
    private val persistQueue = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    /** 串行处理 [persistQueue] 的后台 worker。 */
    private val persistWorker =
        scope.launch {
            for (operation in persistQueue) {
                // 单次写入失败时继续消费队列，否则后续测试或应用写入会永久等待；worker 自身被取消时必须抛出。
                try {
                    operation()
                } catch (e: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw e
                } catch (_: Throwable) {
                    // 单个持久化失败不中断后续写入队列
                }
            }
        }

    // ===== 委托工厂 =====

    /**
     * 创建基本类型委托。
     *
     * @param T 基本类型（String/Int/Boolean/Float/Long）。
     * @param key DataStore 键。
     * @param default 默认值。
     */
    private fun <T> pref(
        key: Preferences.Key<T>,
        default: T,
    ): PrefDelegate<T, T> = PrefDelegate(key, default).also { registerDelegate(key, it) }

    /**
     * 创建对象映射委托。
     *
     * @param T 业务类型。
     * @param P 持久化类型。
     * @param key DataStore 键。
     * @param default 默认值（业务类型）。
     * @param save 业务 → 持久化 转换。
     * @param restore 持久化 → 业务 转换。
     */
    private fun <T, P> pref(
        key: Preferences.Key<P>,
        default: T,
        save: (T) -> P,
        restore: (P) -> T,
    ): PrefDelegate<T, P> = PrefDelegate(key, default, save, restore).also { registerDelegate(key, it) }

    /** 注册委托到映射表，供 [init] 同步内存缓存使用。 */
    private fun <T, P> registerDelegate(
        key: Preferences.Key<P>,
        delegate: PrefDelegate<T, P>,
    ) {
        delegateMap[key] = delegate
    }

    // ===== 偏好项定义 =====

    // --- 账号 & 认证（PRD 7.8） ---

    /** 是否已登录。 */
    var isLogin by pref(PrefKeys.isLogin, false)

    /** 当前登录用户 UID。 */
    var uid by pref(PrefKeys.uid, 0L)

    /** SID（会话标识）。 */
    var sid by pref(PrefKeys.sid, "")

    /** SESSDATA Cookie 值。 */
    var sessData by pref(PrefKeys.sessData, "")

    /** bili_jct（csrf token）。 */
    var biliJct by pref(PrefKeys.biliJct, "")

    /** uid_ck_md5（登录校验值）。 */
    var uidCkMd5 by pref(PrefKeys.uidCkMd5, "")

    /** Token 过期时间。 */
    var tokenExpiredDate by pref(
        PrefKeys.tokenExpiredDate,
        Date(0),
        save = { it.time },
        restore = { Date(it) },
    )

    /** Access Token。 */
    var accessToken by pref(PrefKeys.accessToken, "")

    /** Refresh Token。 */
    var refreshToken by pref(PrefKeys.refreshToken, "")

    /** buvid（设备标识），首次启动自动生成。 */
    var buvid by pref(PrefKeys.buvid, "")

    /** buvid3（Web 端设备标识），首次启动自动生成。 */
    var buvid3 by pref(PrefKeys.buvid3, "")

    /** buvid3 是否已通过 SPI 接口注册（已注册则不再重复获取）。 */
    var buvid3FromSpi by pref(PrefKeys.buvid3FromSpi, false)

    /** 设备 cookie 字符串（buvid3 + b_nut 等），由 SPI 流程获取并持久化。 */
    var deviceCookies by pref(PrefKeys.deviceCookies, "")

    /** 无痕模式（不记录历史）。 */
    var incognitoMode by pref(PrefKeys.incognitoMode, false)

    // --- 网络 & API（PRD 7.5） ---

    /** 接口类型（Web/App）。 */
    var apiType by pref(
        PrefKeys.apiType,
        ApiType.Web,
        save = { it.ordinal },
        restore = { ApiType.fromOrdinal(it) },
    )

    /** 是否启用崩溃日志上传（默认关闭）。 */
    var crashReportEnabled by pref(PrefKeys.crashReportEnabled, false)

    /**
     * 起播前自动测速并选择最优 CDN（默认关闭）。
     *
     * 开启后会对候选播放地址做小流量测速，选择吞吐最优的节点，并缓存测速结果。
     */
    var autoSelectCdn by pref(PrefKeys.autoSelectCdn, false)

    // --- 播放器 - 视频（PRD 7.1） ---

    /** 默认画质。 */
    var defaultQuality by pref(
        PrefKeys.defaultQuality,
        Resolution.R1080P,
        save = { it.code },
        restore = { Resolution.fromCode(it) },
    )

    /** 默认视频编码。 */
    var defaultVideoCodec by pref(
        PrefKeys.defaultVideoCodec,
        VideoCodec.AVC,
        save = { it.ordinal },
        restore = { VideoCodec.fromOrdinal(it) },
    )

    /** 启用视频软解。 */
    var enableSoftwareVideoDecoder by pref(PrefKeys.enableSoftwareVideoDecoder, false)

    /** 播放结束动作。 */
    var actionAfterPlay by pref(
        PrefKeys.actionAfterPlay,
        ActionAfterPlay.PlayNext,
        save = { it.code },
        restore = { ActionAfterPlay.fromCode(it) },
    )

    /** 防烧屏屏保超时时间。 */
    var screensaverTimeout by pref(
        PrefKeys.screensaverTimeout,
        ScreensaverTimeout.ThreeMinutes,
        save = { it.code },
        restore = { ScreensaverTimeout.fromCode(it) },
    )

    /** 自定义播放快捷键（JSON 字符串）。 */
    var playerCustomShortcuts by pref(PrefKeys.playerCustomShortcuts, "")

    // --- 播放器 - 音频（PRD 7.1） ---

    /** 默认音频编码。 */
    var defaultAudio by pref(
        PrefKeys.defaultAudio,
        Audio.A192K,
        save = { it.code },
        restore = { Audio.fromCode(it) },
    )

    /** 启用 FFmpeg 音频软解。 */
    var enableFfmpegAudioRenderer by pref(PrefKeys.enableFfmpegAudioRenderer, false)

    // --- 播放器 - 弹幕（PRD 7.3） ---

    /** 默认弹幕类型（多选，逗号分隔的序号字符串）。 */
    var defaultDanmakuTypes by pref(
        PrefKeys.defaultDanmakuTypes,
        listOf(DanmakuType.All, DanmakuType.Rolling, DanmakuType.Top, DanmakuType.Bottom),
        save = { list -> list.joinToString(",") { it.ordinal.toString() } },
        restore = { str ->
            if (str.isEmpty()) {
                emptyList()
            } else {
                str
                    .split(",")
                    .mapNotNull { runCatching { DanmakuType.entries[it.toInt()] }.getOrNull() }
            }
        },
    )

    /** 默认弹幕大小。 */
    var defaultDanmakuScale by pref(PrefKeys.defaultDanmakuScale, 1.75f)

    /** 默认弹幕透明度。 */
    var defaultDanmakuOpacity by pref(PrefKeys.defaultDanmakuOpacity, 0.7f)

    /** 默认弹幕速度因子。 */
    var defaultDanmakuSpeedFactor by pref(PrefKeys.defaultDanmakuSpeedFactor, 1f)

    /** 默认弹幕显示区域。 */
    var defaultDanmakuArea by pref(PrefKeys.defaultDanmakuArea, 0.5f)

    /** 默认防遮挡蒙版开关。 */
    var defaultDanmakuMask by pref(PrefKeys.defaultDanmakuMask, false)

    // --- 播放器 - 字幕（PRD 7.4） ---

    /** 默认字幕字号（SP）。 */
    var defaultSubtitleFontSize by pref(PrefKeys.defaultSubtitleFontSize, 24)

    /** 默认字幕背景透明度。 */
    var defaultSubtitleBackgroundOpacity by pref(PrefKeys.defaultSubtitleBackgroundOpacity, 0.4f)

    /** 默认字幕底部边距（DP）。 */
    var defaultSubtitleBottomPadding by pref(PrefKeys.defaultSubtitleBottomPadding, 12)

    // --- 播放器 - 界面（PRD 7.1/7.2） ---

    /** 默认播放速度。 */
    var defaultPlaySpeed by pref(
        PrefKeys.defaultPlaySpeed,
        PlaySpeed.X1,
        save = { it.code },
        restore = { PlaySpeed.fromCode(it) },
    )

    /**
     * 显示视频详情页（默认 false）。
     *
     * 【版本变更说明】：原版 BV 默认值为 `true`（点击卡片进入详情页），new BV 依据 PRD 与 AGENTS.md 6.2 规范
     * 「即点即播优先（无冗余详情页跳转）」将其默认值调整为 `false`。未显式设置过的老用户升级后将默认直接全屏起播；
     * 用户仍可在「设置 -> 播放设置」中开启此项恢复先进入详情页，或通过长按卡片在操作弹窗中点击「查看视频详情」。
     */
    var showVideoInfo by pref(PrefKeys.showVideoInfo, false)

    /** 显示常显进度条。 */
    var showPersistentSeek by pref(PrefKeys.showPersistentSeek, false)

    /** 显示播放器调试信息。 */
    var showPlayerDebugInfo by pref(PrefKeys.showPlayerDebugInfo, false)

    // --- 应用界面（PRD 7.2） ---

    /** 界面缩放密度（默认 1f，app 层 init 时按屏幕宽度重新计算）。 */
    var density by pref(PrefKeys.density, 2f)

    /** 启动页（左侧导航项）。 */
    var homeLeftNavItem by pref(
        PrefKeys.homeLeftNavItem,
        LeftNaviItem.Home,
        save = { it.ordinal },
        restore = { LeftNaviItem.fromOrdinal(it) },
    )

    /** 首页置顶 Tab。 */
    var firstHomeTopNavItem by pref(
        PrefKeys.firstHomeTopNavItem,
        HomeTopNavItem.Dynamics,
        save = { it.code },
        restore = { HomeTopNavItem.fromCode(it) },
    )

    /** 个人页置顶 Tab。 */
    var firstPersonalTopNavItem by pref(
        PrefKeys.firstPersonalTopNavItem,
        PersonalTopNavItem.ToView,
        save = { it.ordinal },
        restore = { PersonalTopNavItem.fromOrdinal(it) },
    )

    /** 显示搜索热词。 */
    var showHotword by pref(PrefKeys.showHotword, true)

    /** 主题模式（跟随系统/深色/浅色，TV 客户端默认强制深色）。 */
    var themeMode by pref(
        PrefKeys.themeMode,
        ThemeMode.Dark,
        save = { it.ordinal },
        restore = { ThemeMode.fromOrdinal(it) },
    )

    /** 首页沉浸式 Hero 看板展示模式（默认自动：低内存设备静默降级）。 */
    var homeHeroMode by pref(
        PrefKeys.homeHeroMode,
        HomeHeroMode.Auto,
        save = { it.ordinal },
        restore = { HomeHeroMode.fromOrdinal(it) },
    )

    // --- 存储设置（PRD 7.6） ---

    /** 缓存阈值（MB，0 = 无限制，默认无限制）。 */
    var cacheThreshold by pref(PrefKeys.cacheThreshold, 0)

    /** 缓存自动清空开关（关闭后不自动清理）。 */
    var cacheAutoClean by pref(PrefKeys.cacheAutoClean, true)

    // ===== Flow 属性（用于 Compose collectAsState 实时观察） =====

    /** 主题模式 Flow（实时响应设置变更）。单例复用，防止重复订阅造成协程泄漏。 */
    val themeModeFlow: StateFlow<ThemeMode> by lazy {
        (delegateMap[PrefKeys.themeMode] as? PrefDelegate<ThemeMode, Int>)
            ?.flow
            ?.map { ThemeMode.fromOrdinal(it as? Int ?: 0) }
            ?.stateIn(scope, SharingStarted.Eagerly, themeMode)
            ?: MutableStateFlow(themeMode)
    }

    /** 首页沉浸式 Hero 看板模式 Flow（实时响应设置变更）。单例复用，防止重复订阅造成协程泄漏。 */
    val homeHeroModeFlow: StateFlow<HomeHeroMode> by lazy {
        (delegateMap[PrefKeys.homeHeroMode] as? PrefDelegate<HomeHeroMode, Int>)
            ?.flow
            ?.map { HomeHeroMode.fromOrdinal(it as? Int ?: 0) }
            ?.stateIn(scope, SharingStarted.Eagerly, homeHeroMode)
            ?: MutableStateFlow(homeHeroMode)
    }

    /** Density Flow（实时响应设置变更）。单例复用，防止重复订阅造成协程泄漏。 */
    val densityFlow: StateFlow<Float> by lazy {
        (delegateMap[PrefKeys.density] as? PrefDelegate<Float, Float>)
            ?.flow
            ?.map { it as? Float ?: 2f }
            ?.stateIn(scope, SharingStarted.Eagerly, density)
            ?: MutableStateFlow(density)
    }

    // ===== 初始化 =====

    /**
     * 初始化偏好设置。
     *
     * **必须在 Application.onCreate 调用**，且在依赖 Prefs 的模块初始化之前。
     *
     * 阻塞读取 DataStore 首帧数据，填充所有委托的内存缓存。
     * 之后不再监听 DataStore 变化——所有写入都经过 [PrefDelegate.setValue]，
     * 已同步更新内存缓存，无需 collect 反向同步（且避免部分写入时的竞态）。
     *
     * @param dataStore DataStore 实例（由 Hilt 注入）。
     */
    fun init(dataStore: DataStore<Preferences>) {
        check(!initialized) { "Prefs 已经初始化，禁止重复调用 init()" }
        runBlocking { initSuspend(dataStore) }
    }

    /**
     * Suspend 版本的 [init]，供测试直接调用以避免嵌套 runBlocking。
     *
     * 生产代码应使用 [init]；测试中若已在协程作用域内，应调用此方法代替 [init]，
     * 防止内层 runBlocking 阻塞外层事件循环造成 CI 超时/死锁。
     */
    @androidx.annotation.VisibleForTesting
    internal suspend fun initSuspend(dataStore: DataStore<Preferences>) {
        check(!initialized) { "Prefs 已经初始化，禁止重复调用 initSuspend()" }
        dataStoreRef = dataStore
        initialized = true
        loadFromDataStore()
    }

    /**
     * 从 DataStore 加载首帧数据并填充所有委托的内存缓存。
     *
     * 由 [initSuspend] 调用，负责读取 DataStore 首帧 Preferences、
     * 恢复所有 [PrefDelegate] 的内存值，并确保 buvid / buvid3 已生成。
     */
    private suspend fun loadFromDataStore() {
        val ds = dataStoreRef ?: error("dataStore 未设置")
        val initialPrefs = ds.data.first()
        delegateMap.forEach { (key, delegate) ->
            if (initialPrefs.contains(key)) {
                (delegate as PrefDelegate<Any?, Any?>).flow.value = initialPrefs[key]
            }
        }
        checkAndInitBuvid(initialPrefs)
    }

    /** 检查 buvid / buvid3 是否缺失，缺失则自动生成并持久化。 */
    private fun checkAndInitBuvid(prefs: Preferences) {
        if (!prefs.contains(PrefKeys.buvid) || prefs[PrefKeys.buvid].isNullOrEmpty()) {
            buvid = BuvidGenerator.generateBuvid()
        }
        if (!prefs.contains(PrefKeys.buvid3) || prefs[PrefKeys.buvid3].isNullOrEmpty()) {
            buvid3 = BuvidGenerator.generateBuvid3()
        }
    }

    /**
     * 在持久化协程作用域中执行写操作。
     *
     * 写入请求进入共享 FIFO 队列，由唯一 worker 串行执行。
     */
    internal fun launchPersist(block: suspend () -> Unit) {
        persistQueue.trySend(block)
    }

    /**
     * 重置所有偏好为默认值（测试用）。
     *
     * 清空 DataStore 并重置所有委托的内存缓存为默认值。
     */
    suspend fun clear() {
        check(initialized) { "Prefs 未初始化，无法 clear" }
        runPersistAndWait { dataStore.edit { it.clear() } }
        delegateMap.forEach { (_, delegate) -> delegate.resetToDefault() }
    }

    /** 获取指定偏好键对应的 [MutableStateFlow]（用于 Compose 观察偏好变化）。 */
    @Suppress("UNCHECKED_CAST")
    fun <T> flowOf(key: Preferences.Key<T>): MutableStateFlow<Any?>? = delegateMap[key]?.flow

    // ===== 测试辅助 =====

    /**
     * 重置初始化状态（仅测试用）。
     *
     * 允许在单元测试中重复 [init]：
     * 1. 重置初始化标志与 DataStore 引用。
     * 2. 将所有委托的内存缓存重置为默认值。
     * 3. 保留 [delegateMap] 不清空（委托本身在 object 加载时创建，无法重建）。
     *
     * 生产代码禁止调用。
     */
    @androidx.annotation.VisibleForTesting
    fun resetForTesting() {
        runBlocking { awaitPersistForTesting() }
        initialized = false
        dataStoreRef = null
        delegateMap.forEach { (_, delegate) -> delegate.resetToDefault() }
    }

    /**
     * 等待当前排队的持久化操作全部完成（仅测试用）。
     */
    @androidx.annotation.VisibleForTesting
    suspend fun awaitPersistForTesting() {
        runPersistAndWait { }
    }

    /** 将需要确认完成的操作追加到同一写入队列，并等待 worker 执行完毕。 */
    private suspend fun runPersistAndWait(block: suspend () -> Unit) {
        val completion = CompletableDeferred<Unit>()
        persistQueue.send {
            try {
                block()
                completion.complete(Unit)
            } catch (error: Throwable) {
                completion.completeExceptionally(error)
            }
        }
        completion.await()
    }
}
