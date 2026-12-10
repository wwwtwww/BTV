package dev.frost819.newbv.app.viewmodel.player

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.frost819.newbv.app.data.VideoInfoRepository
import dev.frost819.newbv.app.di.ApplicationScope
import dev.frost819.newbv.app.di.IoDispatcher
import dev.frost819.newbv.app.di.MainDispatcher
import dev.frost819.newbv.app.entity.player.VideoAspectRatio
import dev.frost819.newbv.app.entity.player.VideoListItem
import dev.frost819.newbv.app.ui.action.player.MediaProfileSettingAction
import dev.frost819.newbv.app.ui.component.settings.displayName
import dev.frost819.newbv.app.ui.state.player.MediaProfileState
import dev.frost819.newbv.app.ui.state.player.NextPlayOverlayInfo
import dev.frost819.newbv.app.ui.state.player.PlayerErrorType
import dev.frost819.newbv.app.ui.state.player.PlayerState
import dev.frost819.newbv.app.ui.state.player.PlayerUiEffect
import dev.frost819.newbv.app.ui.state.player.PlayerUiState
import dev.frost819.newbv.app.ui.state.player.SeekerState
import dev.frost819.newbv.app.util.NetworkUtil
import dev.frost819.newbv.app.util.PlaybackCandidate
import dev.frost819.newbv.app.util.PlayerConstants
import dev.frost819.newbv.app.util.VideoCapabilityProvider
import dev.frost819.newbv.app.util.VideoDecodeProfile
import dev.frost819.newbv.app.util.collectCodecs
import dev.frost819.newbv.app.util.findTrack
import dev.frost819.newbv.app.util.orderQualities
import dev.frost819.newbv.app.util.pickDecodableProfile
import dev.frost819.newbv.app.util.trackMatchesCodec
import dev.frost819.newbv.biliapi.entity.ApiType
import dev.frost819.newbv.biliapi.entity.DashVideo
import dev.frost819.newbv.biliapi.entity.PlayData
import dev.frost819.newbv.biliapi.entity.video.HeartbeatVideoType
import dev.frost819.newbv.biliapi.entity.video.VideoDetail
import dev.frost819.newbv.biliapi.entity.video.VideoPage
import dev.frost819.newbv.biliapi.repositories.AuthRepository
import dev.frost819.newbv.biliapi.repositories.CoinRepository
import dev.frost819.newbv.biliapi.repositories.FavoriteRepository
import dev.frost819.newbv.biliapi.repositories.LikeRepository
import dev.frost819.newbv.biliapi.repositories.OneClickTripleActionRepository
import dev.frost819.newbv.biliapi.repositories.VideoPlayRepository
import dev.frost819.newbv.biliapi.util.runSuspendCatching
import dev.frost819.newbv.core.log.Loggers
import dev.frost819.newbv.data.datastore.Audio
import dev.frost819.newbv.data.datastore.Prefs
import dev.frost819.newbv.data.datastore.Resolution
import dev.frost819.newbv.data.datastore.VideoCodec
import dev.frost819.newbv.player.AbstractVideoPlayer
import dev.frost819.newbv.player.CdnSelector
import dev.frost819.newbv.player.VideoPlayerListener
import dev.frost819.newbv.player.VideoPlayerOptions
import dev.frost819.newbv.player.impl.exo.ExoPlayerFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Calendar
import javax.inject.Inject
import dev.frost819.newbv.data.datastore.ApiType as DataApiType

private const val PLAYER_ACTION_TIMEOUT_MS = 10_000L

/** 同时观看人数刷新间隔（cid 就绪后周期轮询）。 */
private const val ONLINE_WATCH_REFRESH_MS = 60_000L

/**
 * 播放器主 ViewModel。
 *
 * 管理视频播放器生命周期、URL 解析与播放、进度同步、心跳上报、
 * 播放结束动作、上下集切换。
 *
 * 不管理弹幕播放器（由 [DanmakuViewModel] 管理）和字幕（由 [SubtitleViewModel] 管理），
 * 但会通过 UI 层协调与它们同步。
 *
 * @param videoPlayRepository 播放数据仓库（URL、弹幕、字幕、蒙版、心跳、缩略图）
 * @param videoInfoRepository 视频信息共享仓库（分集列表、详情）
 * @param authRepository 鉴权仓库（会话凭证）
 * @param exoPlayerFactory ExoPlayer 工厂
 * @param videoCapabilityProvider 设备视频解码能力查询器（选流时过滤超能力组合）
 * @param likeRepository 视频点赞仓库
 * @param coinRepository 视频投币仓库
 * @param favoriteRepository 视频收藏仓库
 * @param oneClickTripleActionRepository 一键三连仓库
 * @param cdnSelector CDN 测速选择器（开启自动选源时用于排序候选地址）
 * @param ioDispatcher IO 协程调度器（测试中可替换为 TestDispatcher）
 * @param mainDispatcher Main 协程调度器（测试中可替换为 TestDispatcher）
 * @param applicationScope 应用级协程作用域（用于 detach 心跳、切集补报等超出 ViewModel 生命周期的任务）
 */
@HiltViewModel
class PlayerViewModel
    @Inject
    constructor(
        private val videoPlayRepository: VideoPlayRepository,
        private val videoInfoRepository: VideoInfoRepository,
        private val authRepository: AuthRepository,
        private val exoPlayerFactory: ExoPlayerFactory,
        private val videoCapabilityProvider: VideoCapabilityProvider,
        private val likeRepository: LikeRepository,
        private val coinRepository: CoinRepository,
        private val favoriteRepository: FavoriteRepository,
        private val oneClickTripleActionRepository: OneClickTripleActionRepository,
        private val cdnSelector: CdnSelector,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        @MainDispatcher private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
        @ApplicationScope private val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
    ) : ViewModel() {
        private val logger = Loggers.get("PlayerViewModel")

        /** 视频播放器实例，供 Compose `AndroidView` 绑定。 */
        var videoPlayer: AbstractVideoPlayer? by mutableStateOf(null)
            private set

        private var playData: PlayData? = null

        /** 本次播放已尝试过的「画质|编码」组合，用于解码回退去重与终止。 */
        private val attemptedDecodeProfiles = mutableSetOf<String>()

        /** 当前视频轨道按推荐顺序排列的 CDN 候选（开启自动选源时按测速排序）。 */
        private var videoCdnCandidates: List<String> = emptyList()

        /** 当前音频轨道按推荐顺序排列的 CDN 候选。 */
        private var audioCdnCandidates: List<String> = emptyList()

        /** 运行时 CDN 回退已尝试到的候选下标。 */
        private var cdnFallbackIndex = 0

        /** 标记当前播放器会话是否已完成初次初始化。从详情页/UP空间返回时据此恢复播放而非重新初次初始化。 */
        var hasInitializedSession: Boolean = false
            private set

        private val _uiState = MutableStateFlow(PlayerUiState())
        val uiState = _uiState.asStateFlow()

        private val _seekerState = MutableStateFlow(SeekerState())
        val seekerState = _seekerState.asStateFlow()

        /** 当前视频共享状态（交互 + 历史）。 */
        val videoSharedState = videoInfoRepository.videoSharedState

        private val _uiEffect = MutableSharedFlow<PlayerUiEffect>(extraBufferCapacity = 1)
        val uiEffect = _uiEffect.asSharedFlow()

        /**
         * 切换视频时发出的事件流。
         *
         * UI 层（[VideoPlayerScreen]）收集此流，在切换视频时协调
         * [DanmakuViewModel] 和 [SubtitleViewModel] 的重载。
         */
        private val _videoSwitchEvent = MutableSharedFlow<VideoSwitchEvent>(extraBufferCapacity = 1)
        val videoSwitchEvent = _videoSwitchEvent.asSharedFlow()

        private var seekerUpdateJob: Job? = null
        private var debugInfoUpdateJob: Job? = null
        private var clockUpdateJob: Job? = null
        private var heartbeatJob: Job? = null
        private var loadVideoJob: Job? = null
        private var backToStartCountdownJob: Job? = null
        private var playNextCountdownJob: Job? = null
        private var shortcutTipJob: Job? = null
        private var previewTipCountdownJob: Job? = null
        private var onlineWatchJob: Job? = null
        private var bufferingWatchdogJob: Job? = null

        /**
         * cid==0 路径的详情补齐协程。
         *
         * 该协程负责：加载详情补齐 cid（写回 [uiState]）→ 发起资源加载。
         * 切换事件已在 [playNewVideo] 中以 cid==0 立即广播用于清空旧弹幕/字幕，
         * 本协程不再重复广播，实际加载由 UI 层观察 [uiState] 的 cid 补齐后驱动。
         * 必须保存为可取消的 Job，否则快速切集时陈旧协程仍会以过期的 aid 发起多余的
         * [loadVideoWithResources]，由 [cancelPlaybackScopedJobs] 统一取消。
         */
        private var deferredDetailJob: Job? = null

        /**
         * cid!=0 路径的详情加载协程（仅用于读取历史进度，不发起资源加载）。
         *
         * 与 [deferredDetailJob] 互为对称分支：cid==0 时走 [deferredDetailJob]（补齐 cid + 加载资源），
         * cid!=0 时走本协程（只加载详情拿历史断点）。两条路径都会向 [uiState] 写入 lastPlayed，
         * 都必须登记为可取消 Job 并施加 [playRequestId] 守卫，防止快速切集时旧协程以过期进度覆盖新请求。
         */
        private var detailJob: Job? = null

        /**
         * 播放请求序号，每次 [playNewVideo] 调用递增 1。
         *
         * 为什么不能用 aid 比对做陈旧性守卫：aid 只能区分「换了个视频」，无法区分
         * 「同一视频换分P」（aid 相同、cid 不同）。[deferredDetailJob] 与 [detailJob] 在 IO 线程异步
         * 补齐 cid 后再发起资源加载，期间用户可能再次切集；若只比对 aid，同 aid 的切集
         * 会让旧协程误判自己仍是当前请求，从而以过期的 cid 起播（播错分P）。
         * requestId 精确到每一次播放请求，只有最新发起的那次才能通过守卫。
         *
         * 与 [cancelPlaybackScopedJobs] 中的 `deferredDetailJob?.cancel()` + `detailJob?.cancel()` 互为双保险：
         * cancel 只能作用于仍停在挂起点上的协程，而 requestId 比对覆盖「已过最后一个挂起点、
         * 正在同步执行」以及跨线程调度导致的取消信号时序窗口。
         *
         * @Volatile 保证主线程写入后 IO 线程能立即读到最新值：在 ARM TV 弱内存序平台上，
         * 处理器缓存可能导致读线程看到陈旧值，使 requestId 守卫静默失效；@Volatile
         * 建立 happens-before 关系，覆盖 cancel() 无法中断的「已过最后一个挂起点、正在同步执行」窗口。
         */
        @Volatile
        private var playRequestId = 0L
        private var appContext: Context? = null

        /** 标记是否已在本次播放会话中跳转到历史进度，避免暂停恢复时重复跳转。 */
        private var hasSeekToHistoryPosition = false

        /**
         * 切换视频事件。
         *
         * UI 层收到后立即清空旧弹幕/字幕；[cid] 为有效值时同步加载新资源，
         * 为 0 时视为 pending 标记（详情尚未补齐 cid），加载延后到 uiState.cid 补齐后。
         *
         * @param aid 新视频 AV 号
         * @param cid 新视频 CID；0 表示 cid 待详情补齐（pending）
         */
        data class VideoSwitchEvent(
            val aid: Long,
            val cid: Long,
        )

        private val videoPlayerListener =
            object : VideoPlayerListener {
                override fun onError(error: Exception) {
                    logger.info { "onError: $error" }
                    stopBufferingWatchdog()
                    // 自动选源模式下，优先尝试切换到下一个候选 CDN，避免单个节点故障导致播放中断
                    if (Prefs.autoSelectCdn && tryNextCdnFallback()) return
                    val isDisconnected = appContext?.let { !NetworkUtil.isNetworkConnected(it) } ?: false
                    val errorType =
                        if (isDisconnected) {
                            PlayerErrorType.NetworkDisconnected
                        } else {
                            PlayerErrorType.Generic
                        }
                    val errorMsg = if (isDisconnected) "网络连接已断开，请检查网络设置" else (error.message ?: "Unknown error")
                    _uiState.update {
                        it.copy(
                            playerState =
                                PlayerState.Error(
                                    message = errorMsg,
                                    type = errorType,
                                    canDowngradeQuality = canDowngradeQuality(),
                                ),
                            isBuffering = false,
                        )
                    }
                }

                override fun onVideoDecodeUnsupported() {
                    logger.info {
                        "onVideoDecodeUnsupported: qn=${_uiState.value.mediaProfileState.qualityId}, " +
                            "codec=${_uiState.value.mediaProfileState.videoCodec}"
                    }
                    viewModelScope.launch { handleDecodeUnsupported() }
                }

                override fun onReady() {
                    logger.info { "onReady" }
                    _uiState.update { it.copy(playerState = PlayerState.Ready) }
                    updatePlaySpeed(forceUpdate = true)
                    startSeekerUpdater()
                    startDebugInfoUpdater()
                }

                override fun onPlay() {
                    logger.info { "onPlay" }
                    stopBufferingWatchdog()
                    _uiState.update { it.copy(playerState = PlayerState.Playing, isBuffering = false) }
                    if (_uiState.value.lastPlayed > 0) {
                        seekToLastPlayed()
                        _uiState.update { it.copy(lastPlayed = 0) }
                    }
                }

                override fun onPause() {
                    logger.info { "onPause" }
                    _uiState.update { it.copy(playerState = PlayerState.Paused) }
                }

                override fun onBuffering() {
                    logger.info { "onBuffering" }
                    _uiState.update { it.copy(isBuffering = true) }
                    startBufferingWatchdog()
                }

                override fun onEnd() {
                    logger.info { "onEnd" }
                    stopBufferingWatchdog()
                    stopSeekerUpdater()
                    stopDebugInfoUpdater()
                    _uiState.update { it.copy(playerState = PlayerState.Ended) }
                    viewModelScope.launch { _uiEffect.emit(PlayerUiEffect.PlayEnded) }
                }

                override fun onSeekBack(seekBackIncrementMs: Long) {}

                override fun onSeekForward(seekForwardIncrementMs: Long) {}
            }

        /**
         * 初始化播放器状态。
         *
         * @param aid 视频 AV 号
         * @param cid 视频 CID
         * @param epid 番剧分集 ID（UGC 为 null）
         * @param title 视频标题
         * @param lastPlayed 上次播放位置（秒）
         * @param fromSeason 是否为番剧播放
         * @param subType 番剧子类型
         * @param seasonId 番剧 season ID
         * @param authorMid UP 主 mid
         * @param authorName UP 主名称
         */
        fun init(
            aid: Long,
            cid: Long,
            epid: Int?,
            title: String,
            lastPlayed: Int,
            fromSeason: Boolean,
            subType: Int,
            seasonId: Int,
            authorMid: Long = 0,
            authorName: String,
        ) {
            _uiState.update {
                it.copy(
                    aid = aid,
                    cid = cid,
                    epid = epid.takeIf { it != null && it != 0 },
                    seasonId = seasonId,
                    title = title,
                    lastPlayed = lastPlayed,
                    fromSeason = fromSeason,
                    subType = subType,
                    authorMid = authorMid,
                    authorName = authorName,
                    // 按用户偏好重置媒体格式，避免沿用上一个视频的画质/编码
                    mediaProfileState =
                        MediaProfileState(
                            qualityId = Prefs.defaultQuality.code,
                            videoCodec = Prefs.defaultVideoCodec,
                            audio = Prefs.defaultAudio,
                        ),
                )
            }

            // 标记会话已完成初次初始化：从详情页/UP空间返回时据此恢复播放而非重新初始化
            hasInitializedSession = true
            startClockUpdater()
            // 同时观看人数观察者：监听 cid 变化即时拉取，就绪后周期刷新
            startOnlineWatchingObserver()
        }

        /**
         * 加载视频详情（相关视频、历史进度等）。
         *
         * 视频列表由详情页在导航前通过 [VideoInfoRepository] 填充。
         * 若播放器直接打开（无详情页上下文），列表为空，仅加载详情用于相关视频和历史。
         *
         * 加载完成后，仅当历史 cid 与当前播放 cid 一致时才应用断点续播，
         * 避免多 P 视频中把 P2 的进度应用到 P1。
         *
         * @param aid 视频 AV 号
         */
        suspend fun loadVideoDetail(
            aid: Long,
            bvid: String = "",
        ) {
            videoInfoRepository
                .loadVideoDetail(aid, getApiType(), bvid)
                ?.takeIf { it.aid == _uiState.value.aid }
                ?.let { detail ->
                    _uiState.update {
                        it.copy(
                            // 详情接口返回的 cid 是视频默认分P（第一个分P）。仅当进入时
                            // 未携带 cid（直进播放器，cid=0）才用它补齐；点击指定分P进入时
                            // 必须保留传入的 cid，覆盖会导致播放的不是所选分P
                            cid = if (it.cid == 0L) detail.cid else it.cid,
                            authorMid = detail.author.mid,
                            authorName = detail.author.name,
                        )
                    }
                    populateVideoListFromDetail(detail)
                    val sharedState = videoInfoRepository.videoSharedState.value
                    val historyCid = sharedState?.lastPlayedCid ?: 0L
                    val historyTime = sharedState?.lastPlayedTime ?: 0
                    if (historyCid == _uiState.value.cid && historyTime > 0) {
                        _uiState.update { it.copy(lastPlayed = historyTime) }
                    }
                }
        }

        /** 根据详情自动补全多 P 分集或合集播放列表，确保即点即播和切集后都能连播下一集。 */
        private fun populateVideoListFromDetail(detail: VideoDetail) {
            val currentList = videoInfoRepository.videoListFor(detail.aid)
            val currentItem = currentList.firstOrNull { it.aid == detail.aid }
            val isListIncomplete =
                currentItem == null ||
                    (currentList.size == 1 && currentItem.ugcPages.isNullOrEmpty())
            if (!isListIncomplete) return

            val ugcSeason = detail.ugcSeason
            if (ugcSeason != null && ugcSeason.sections.isNotEmpty()) {
                val targetSection =
                    ugcSeason.sections.firstOrNull { section ->
                        section.episodes.any { it.aid == detail.aid }
                    } ?: ugcSeason.sections.first()
                val episodeList =
                    targetSection.episodes.map { ep ->
                        val epPages =
                            if (ep.aid == detail.aid) {
                                detail.pages.takeIf { it.size > 1 }
                            } else {
                                null
                            }
                        VideoListItem(
                            aid = ep.aid,
                            cid = ep.cid,
                            title = ep.title,
                            ugcPages = epPages,
                        )
                    }
                videoInfoRepository.updateVideoList(episodeList)
            } else if (detail.pages.size > 1) {
                videoInfoRepository.updateVideoList(
                    listOf(
                        VideoListItem(
                            aid = detail.aid,
                            cid = detail.cid,
                            title = detail.title,
                            ugcPages = detail.pages,
                        ),
                    ),
                )
            }
        }

        /**
         * 启动同时观看人数观察者（[init] 时启动，随播放器会话存续）。
         *
         * 响应式监听 uiState 的 cid 变化：cid 就绪（直进时详情返回、
         * init 携带有效 cid、播放器内切集）时立即拉取，之后按
         * [ONLINE_WATCH_REFRESH_MS] 周期刷新。
         * [collectLatest] 保证切集瞬间取消旧 cid 的在途请求与等待。
         * 每轮循环读取实时 uiState，防御 cid 中途失效的边界情况。
         * 请求失败静默忽略（保留现有文案），绝不影响播放（参考 blbl 降级策略）。
         */
        private fun startOnlineWatchingObserver() {
            onlineWatchJob?.cancel()
            onlineWatchJob =
                viewModelScope.launch {
                    _uiState
                        .map { it.cid }
                        .filter { it > 0L }
                        .distinctUntilChanged()
                        .collectLatest {
                            while (isActive) {
                                val state = _uiState.value
                                if (state.cid > 0L && state.aid > 0L) {
                                    fetchOnlineWatching(state)
                                }
                                delay(ONLINE_WATCH_REFRESH_MS)
                            }
                        }
                }
        }

        /**
         * 拉取一次同时观看人数并更新 uiState。
         *
         * @param state 当前 UI 状态（提供 aid/cid）
         */
        private suspend fun fetchOnlineWatching(state: PlayerUiState) {
            runSuspendCatching {
                withTimeout(PLAYER_ACTION_TIMEOUT_MS) {
                    videoInfoRepository.getOnlineWatchingText(
                        aid = state.aid,
                        cid = state.cid,
                        preferApiType = getApiType(),
                    )
                }
            }.onSuccess { text ->
                if (text != null) _uiState.update { it.copy(onlineWatching = text) }
            }.onFailure { error ->
                logger.error(error) { "Failed to fetch online watching count" }
            }
        }

        /** 停止同时观看人数观察者。 */
        private fun stopOnlineWatchingPolling() {
            onlineWatchJob?.cancel()
            onlineWatchJob = null
        }

        /**
         * 初始化视频播放器实例。
         *
         * 根据 Prefs 中的 API 类型设置 User-Agent 和 Referer，
         * 创建 ExoPlayer 并绑定事件监听器。
         */
        fun initVideoPlayer(context: Context) {
            appContext = context.applicationContext
            val apiType = Prefs.apiType
            val options =
                VideoPlayerOptions(
                    userAgent =
                        PlayerConstants.getUserAgent(
                            if (apiType == DataApiType.App) ApiType.App else ApiType.Web,
                        ),
                    referer =
                        PlayerConstants.getReferer(
                            if (apiType == DataApiType.App) ApiType.App else ApiType.Web,
                        ),
                    enableFfmpegAudioRenderer = Prefs.enableFfmpegAudioRenderer,
                    enableSoftwareVideoDecoder = Prefs.enableSoftwareVideoDecoder,
                )

            val newPlayer = exoPlayerFactory.create(context.applicationContext, options)
            newPlayer.setPlayerEventListener(videoPlayerListener)
            videoPlayer = newPlayer

            val initialSpeed = Prefs.defaultPlaySpeed.speed
            _uiState.update { it.copy(playSpeed = initialSpeed) }
            newPlayer.speed = initialSpeed
        }

        /** 释放播放器资源，同步进度到 B 站。 */
        fun detachPlayer() {
            hasInitializedSession = false
            // 卸载同样作废在飞的播放请求：release 后不得再由 deferred 详情协程发起起播
            playRequestId++
            cancelPlaybackScopedJobs()
            syncProgress(scope = applicationScope, isDetaching = true)
            videoPlayer?.release()
            videoPlayer = null
            stopBufferingWatchdog()
            stopSeekerUpdater()
            stopDebugInfoUpdater()
            stopOnlineWatchingPolling()
            clockUpdateJob?.cancel()
        }

        /** 播放/暂停切换。 */
        fun togglePlayPause() {
            val player = videoPlayer ?: return
            if (player.isPlaying) {
                player.pause()
            } else {
                player.start()
            }
        }

        /** 暂停视频，不改变其它播放器设置。 */
        fun pausePlayback() {
            if (videoPlayer?.isPlaying == true) videoPlayer?.pause()
        }

        /** 恢复视频播放。 */
        fun resumePlayback() {
            if (videoPlayer?.isPlaying != true) videoPlayer?.start()
        }

        /** 切换当前视频点赞状态，并同步详情页。 */
        fun toggleVideoLike() {
            val aid = _uiState.value.aid.takeIf { it > 0L } ?: return
            val current =
                videoInfoRepository.videoSharedState.value
                    ?.takeIf { it.aid == aid }
                    ?.liked ?: false
            viewModelScope.launch {
                runSuspendCatching {
                    withTimeout(PLAYER_ACTION_TIMEOUT_MS) {
                        likeRepository.updateVideoLiked(aid = aid, like = !current, preferApiType = getApiType())
                    }
                }.onSuccess {
                    videoInfoRepository.updateVideoActionState(aid = aid, liked = !current)
                }.onFailure { error ->
                    logger.error(error) { "Failed to toggle video like: aid=$aid" }
                    _uiEffect.emit(PlayerUiEffect.ShowToast("点赞失败: ${error.message ?: "未知错误"}"))
                }
            }
        }

        /** 为当前视频投一枚硬币，并同步详情页。 */
        fun sendVideoCoin() {
            val aid = _uiState.value.aid.takeIf { it > 0L } ?: return
            viewModelScope.launch {
                runSuspendCatching {
                    withTimeout(PLAYER_ACTION_TIMEOUT_MS) {
                        coinRepository.sendVideoCoin(aid = aid, preferApiType = getApiType())
                    }
                }.onSuccess {
                    videoInfoRepository.updateVideoActionState(aid = aid, coined = true)
                }.onFailure { error ->
                    logger.error(error) { "Failed to send video coin: aid=$aid" }
                    _uiEffect.emit(PlayerUiEffect.ShowToast("投币失败: ${error.message ?: "未知错误"}"))
                }
            }
        }

        /** 收藏当前视频到默认收藏夹，并同步详情页。 */
        fun toggleVideoFavorite() {
            val aid = _uiState.value.aid.takeIf { it > 0L } ?: return
            val current =
                videoInfoRepository.videoSharedState.value
                    ?.takeIf { it.aid == aid }
                    ?.favorited ?: false
            viewModelScope.launch {
                runSuspendCatching {
                    withTimeout(PLAYER_ACTION_TIMEOUT_MS) {
                        val folders =
                            favoriteRepository.getAllFavoriteFolderMetadataList(
                                mid = authRepository.mid ?: error("未登录"),
                                rid = aid,
                                preferApiType = getApiType(),
                            )
                        val selected = folders.filter { it.videoInThisFav }.map { it.id }
                        val defaultFolder = folders.firstOrNull { it.title == "默认收藏夹" }?.id
                        if (current) {
                            favoriteRepository.updateVideoToFavoriteFolder(
                                aid = aid,
                                addMediaIds = emptyList(),
                                delMediaIds = selected,
                                preferApiType = getApiType(),
                            )
                        } else {
                            favoriteRepository.updateVideoToFavoriteFolder(
                                aid = aid,
                                addMediaIds = listOfNotNull(defaultFolder),
                                delMediaIds = emptyList(),
                                preferApiType = getApiType(),
                            )
                        }
                    }
                }.onSuccess {
                    videoInfoRepository.updateVideoActionState(aid = aid, favorited = !current)
                }.onFailure { error ->
                    logger.error(error) { "Failed to toggle video favorite: aid=$aid" }
                    _uiEffect.emit(PlayerUiEffect.ShowToast("收藏失败: ${error.message ?: "未知错误"}"))
                }
            }
        }

        /** 执行当前视频一键三连，并同步详情页。 */
        fun oneClickTripleAction() {
            val aid = _uiState.value.aid.takeIf { it > 0L } ?: return
            val bvid = videoInfoRepository.videoDetail.value?.bvid
            viewModelScope.launch {
                runSuspendCatching {
                    withTimeout(PLAYER_ACTION_TIMEOUT_MS) {
                        oneClickTripleActionRepository.sendVideoOneClickTripleAction(
                            aid = aid,
                            bvid = bvid,
                            preferApiType = getApiType(),
                        )
                    }
                }.onSuccess { result ->
                    if (result != null) {
                        videoInfoRepository.updateVideoActionState(
                            aid = aid,
                            liked = result.like,
                            coined = result.coin,
                            favorited = result.fav,
                        )
                    }
                    _uiEffect.emit(PlayerUiEffect.ShowToast("一键三连"))
                }.onFailure { error ->
                    logger.error(error) { "Failed to send one-click triple action: aid=$aid" }
                    _uiEffect.emit(PlayerUiEffect.ShowToast("一键三连失败: ${error.message ?: "未知错误"}"))
                }
            }
        }

        /** 跳转到指定位置（毫秒）。 */
        fun seekToTime(time: Long) {
            videoPlayer?.seekTo(time)
            _seekerState.update { it.copy(currentTime = time) }
        }

        /** 回到开头。 */
        fun backToStart() {
            backToStartCountdownJob?.cancel()
            _uiState.update { it.copy(showBackToStart = false) }
            videoPlayer?.seekTo(0)
        }

        /** 立即播放下一集。 */
        fun playNextNow() {
            playNextCountdownJob?.cancel()
            _uiState.update { it.copy(showSkipToNextEp = false, nextPlayInfo = null, nextPlayCountdownSec = 0) }
            val target = findNextPlayTarget()
            if (target != null) {
                playNextTarget(target)
            } else {
                showShortcutTip("没有下一集")
            }
        }

        /** 立即播放上一集。 */
        fun playPreviousNow() {
            playNextCountdownJob?.cancel()
            _uiState.update { it.copy(showSkipToNextEp = false, nextPlayInfo = null, nextPlayCountdownSec = 0) }
            val target = findPreviousPlayTarget()
            if (target != null) {
                playNextTarget(target)
            } else {
                showShortcutTip("没有上一集")
            }
        }

        /** 显示快捷键提示；新的提示会覆盖旧提示并重新计时。 */
        fun showShortcutTip(text: String) {
            shortcutTipJob?.cancel()
            _uiState.update { it.copy(shortcutTipText = text) }
            shortcutTipJob =
                viewModelScope.launch {
                    delay(PlayerConstants.PLAYER_TIP_DURATION_MS)
                    _uiState.update { it.copy(shortcutTipText = null) }
                }
        }

        /** 取消自动播放下一集。 */
        fun cancelPlayNext() {
            playNextCountdownJob?.cancel()
            _uiState.update { it.copy(showSkipToNextEp = false, nextPlayInfo = null, nextPlayCountdownSec = 0) }
        }

        /**
         * 播放结束后的统一入口。
         *
         * 循环模式回到开头，否则根据 [Prefs.actionAfterPlay] 决定后续动作。
         */
        fun onPlaybackEnded() {
            if (_uiState.value.isLooping) {
                backToStart()
            } else {
                checkAndPlayNext()
            }
        }

        /**
         * 播放结束后的检查逻辑。
         *
         * 根据 Prefs.actionAfterPlay 决定：暂停 / 播放下一集 / 退出 / 播放相关视频。
         */
        fun checkAndPlayNext() {
            when (Prefs.actionAfterPlay) {
                dev.frost819.newbv.data.datastore.ActionAfterPlay.Pause -> return
                dev.frost819.newbv.data.datastore.ActionAfterPlay.Exit -> {
                    viewModelScope.launch { _uiEffect.emit(PlayerUiEffect.FinishActivity) }
                    return
                }
                dev.frost819.newbv.data.datastore.ActionAfterPlay.PlayRelated -> {
                    val firstRelated = videoInfoRepository.relatedVideos.value.firstOrNull()
                    if (firstRelated != null) {
                        startNextEpisodeCountdown(
                            NextPlayTarget.VideoItem(
                                VideoListItem(
                                    aid = firstRelated.aid,
                                    cid = firstRelated.cid,
                                    title = firstRelated.title,
                                ),
                            ),
                        )
                        return
                    }
                }
                dev.frost819.newbv.data.datastore.ActionAfterPlay.PlayNext -> { /* 继续执行 */ }
            }

            val nextTarget = findNextPlayTarget()
            if (nextTarget != null) {
                startNextEpisodeCountdown(nextTarget)
            } else {
                viewModelScope.launch { _uiEffect.emit(PlayerUiEffect.FinishActivity) }
            }
        }

        /**
         * 切换播放视频。
         *
         * 同步旧视频进度，更新 UI 状态，重新加载资源。
         * 通过 [videoSwitchEvent] 通知 UI 层协调弹幕/字幕重载。
         *
         * 每次调用都会作废上一个在飞的播放请求（递增 [playRequestId] +
         * 取消 [deferredDetailJob] / [detailJob]），确保「同 aid 换分P」的快速切集不会
         * 被旧详情协程以过期 cid 起播。
         */
        fun playNewVideo(newVideo: VideoListItem) {
            // 本次播放请求的序号快照：异步详情协程凭它判断自己是否已被更新的请求取代
            // （见 [playRequestId]，aid 比对无法覆盖「同 aid 换分P」的场景）
            playRequestId++
            val currentRequestId = playRequestId
            videoPlayer?.pause()
            hasSeekToHistoryPosition = false
            cancelPlaybackScopedJobs()

            val state = _uiState.value
            val shouldUpdateDetail = state.aid != newVideo.aid
            val shouldUpdateList = videoInfoRepository.videoListFor(state.aid).none { it.aid == newVideo.aid }

            // 切集前上报上一集进度：使用 applicationScope 独立任务，避免与新集周期心跳互相取消
            val previousState = _uiState.value
            val currentPlayer = videoPlayer
            if (currentPlayer != null) {
                // 切集必须先取消上一集仍在飞行中的心跳任务，否则它可能在 aid/cid 被覆写后
                // 继续以过期参数上报。注意：本处补报任务刻意不赋值给 heartbeatJob
                // （与 [syncProgress] 的写法不同），否则会在新集下一次 syncProgress 时被取消，
                // 导致上一集进度丢失；因此这里只 cancel 旧任务、不接管新任务。
                heartbeatJob?.cancel()
                val currentTime = (currentPlayer.currentPosition.coerceAtLeast(0) / 1000).toInt()
                val totalTime = (currentPlayer.duration.coerceAtLeast(0) / 1000).toInt()
                val reportTime = if (totalTime > 0 && currentTime >= totalTime) -1 else currentTime
                videoInfoRepository.updateHistory(reportTime, previousState.cid)
                if (!Prefs.incognitoMode) {
                    applicationScope.launch(ioDispatcher) {
                        try {
                            withTimeout(PlayerConstants.HEARTBEAT_DETACH_TIMEOUT_MS) {
                                uploadHistory(previousState, reportTime)
                            }
                        } catch (e: Exception) {
                            logger.warn { "Failed to upload switch episode history: $e" }
                        }
                    }
                }
            }

            // 清空旧视频状态，防止新视频加载失败时残留旧数据
            playData = null
            stopBufferingWatchdog()
            stopSeekerUpdater()
            stopDebugInfoUpdater()

            _uiState.update {
                it.copy(
                    aid = newVideo.aid,
                    cid = newVideo.cid,
                    epid = newVideo.epid,
                    seasonId = newVideo.seasonId ?: 0,
                    title = newVideo.title,
                    lastPlayed = 0,
                    isBuffering = true,
                    playerState = PlayerState.Ready,
                    videoShot = null,
                    danmakuMask = null,
                    subtitleList = emptyList(),
                    subtitleData = emptyList(),
                    subtitleId = -1L,
                    availableQuality = emptyMap(),
                    availableVideoCodec = emptyList(),
                    availableAudio = emptyList(),
                    onlineWatching = "",
                    showPreviewTip = false,
                    showSkipToNextEp = false,
                    nextPlayInfo = null,
                    nextPlayCountdownSec = 0,
                    showBackToStart = false,
                    shortcutTipText = null,
                    mediaProfileState =
                        MediaProfileState(
                            qualityId = state.mediaProfileState.qualityId,
                            videoCodec = state.mediaProfileState.videoCodec,
                            audio = state.mediaProfileState.audio,
                        ),
                )
            }
            resetDecodeFallbackState()

            // 通知 UI 层切换视频（非阻塞，避免卡住 playNewVideo）。
            // 无条件立即广播：cid 有效时 UI 直接清空并加载弹幕/字幕；
            // cid==0 时以 cid=0 作为 pending 标记，UI 收到后立即清空旧覆盖层，
            // 实际加载交由下方详情协程补齐 cid 后由 UI 观察 uiState.cid 驱动，
            // 避免旧视频弹幕在补齐期间（最长 5s）继续叠画。
            viewModelScope.launch { _videoSwitchEvent.emit(VideoSwitchEvent(newVideo.aid, newVideo.cid)) }

            // 加载详情：cid==0 时同步等待补齐（loadVideoWithResources 依赖 cid），否则异步
            // deferredResourceLoad=true 表示资源加载已移交详情协程，确保 cid 写入 happen-before 读取
            var deferredResourceLoad = false
            if (shouldUpdateDetail) {
                if (newVideo.cid == 0L) {
                    // cid 缺失时必须先拿到详情补齐，再发起资源加载
                    deferredDetailJob =
                        viewModelScope.launch(ioDispatcher) {
                            try {
                                val loadedDetail =
                                    withTimeout(5_000L) {
                                        videoInfoRepository.loadVideoDetail(newVideo.aid, getApiType())
                                    }
                                // 详情已返回但期间又发起了新的播放请求：本协程过期，
                                // 不得再写回 cid / 历史进度标记，避免污染新请求的状态
                                if (currentRequestId != playRequestId) return@launch
                                val detail = loadedDetail ?: videoInfoRepository.videoDetail.value
                                if (detail != null && detail.aid == _uiState.value.aid) {
                                    _uiState.update {
                                        it.copy(
                                            cid = if (it.cid == 0L) detail.cid else it.cid,
                                            authorMid = detail.author.mid,
                                            authorName = detail.author.name,
                                        )
                                    }
                                    populateVideoListFromDetail(detail)
                                }
                                // 详情返回后应用历史进度（仅一次性）
                                val sharedState = videoInfoRepository.videoSharedState.value
                                val historyCid = sharedState?.lastPlayedCid ?: 0L
                                val historyTime = sharedState?.lastPlayedTime ?: 0
                                val resolvedCid = _uiState.value.cid
                                if (historyCid == resolvedCid && historyTime > 0 && !hasSeekToHistoryPosition) {
                                    _uiState.update { it.copy(lastPlayed = historyTime) }
                                    hasSeekToHistoryPosition = true
                                }
                            } catch (e: TimeoutCancellationException) {
                                logger.warn { "fetchVideoDetail timeout for aid=${newVideo.aid}" }
                            } catch (e: CancellationException) {
                                // 取消信号必须重抛：快速切集/detach 时本协程被 cancelPlaybackScopedJobs 取消，
                                // 若吞掉则会继续执行下面的资源加载
                                throw e
                            } catch (e: Exception) {
                                logger.warn(e) { "异步加载视频详情/历史进度异常: aid=${newVideo.aid}, cid=${newVideo.cid}" }
                            }
                            // 陈旧性守卫：详情加载期间已再次发起播放请求（或已卸载）时，本协程已过期，直接退出。
                            // 必须按 [playRequestId] 比对而非 aid：同 aid 换分P 时 aid 比对会误判为
                            // 「仍是当前视频」，让旧协程以过期 cid 起播（播错分P）。
                            if (currentRequestId != playRequestId) return@launch
                            // 详情已尽量补齐 cid（协程内顺序保证：写入 _uiState happen-before 此处的读取）
                            // 超时/异常降级时以当前能拿到的最好 cid（可能为 0 兜底）继续发起资源加载
                            // 切换事件已在 playNewVideo 立即广播（cid=0 清空信号），此处不再重复；
                            // UI 层通过观察 uiState.cid 从 0 变为有效值来加载弹幕/字幕
                            loadVideoWithResources()
                        }
                    // cid==0 路径的资源加载已移交协程，跳过函数末尾的同步调用
                    deferredResourceLoad = true
                } else {
                    val rid = playRequestId // 快照当前请求序号
                    detailJob =
                        viewModelScope.launch(ioDispatcher) {
                            try {
                                val loadedDetail = videoInfoRepository.loadVideoDetail(newVideo.aid, getApiType())
                                // 陈旧性守卫：详情加载期间已再次发起播放请求时，本协程过期，
                                // 不得以旧视频的进度覆盖当前 uiState.lastPlayed
                                if (rid != playRequestId) return@launch
                                val detail = loadedDetail ?: videoInfoRepository.videoDetail.value
                                if (detail != null && detail.aid == _uiState.value.aid) {
                                    _uiState.update {
                                        it.copy(
                                            authorMid = detail.author.mid,
                                            authorName = detail.author.name,
                                        )
                                    }
                                    populateVideoListFromDetail(detail)
                                }
                                // 仅当历史 cid 与当前播放 cid 一致时才应用断点续播
                                val sharedState = videoInfoRepository.videoSharedState.value
                                val historyCid = sharedState?.lastPlayedCid ?: 0L
                                val historyTime = sharedState?.lastPlayedTime ?: 0
                                if (historyCid == newVideo.cid && historyTime > 0 && !hasSeekToHistoryPosition) {
                                    _uiState.update { it.copy(lastPlayed = historyTime) }
                                    hasSeekToHistoryPosition = true
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                logger.warn(e) { "异步加载视频详情/历史进度异常: aid=${newVideo.aid}, cid=${newVideo.cid}" }
                            }
                        }
                }
            }
            if (shouldUpdateList) {
                videoInfoRepository.updateVideoList(listOf(newVideo))
            }

            // cid==0 路径已在详情协程内加载，避免以未补齐的 cid=0 起播（多 P 会播错分 P）
            if (!deferredResourceLoad) {
                loadVideoWithResources()
            }
        }

        /** 在应用级作用域中同步当前播放进度（用于页面离开组合时保存，不销毁播放器）。 */
        fun syncProgressToApplicationScope() {
            syncProgress(scope = applicationScope, updateLocal = true, isDetaching = false)
        }

        /** 发送心跳（进度上报）。 */
        fun trySendHeartbeat() {
            syncProgress(scope = viewModelScope, updateLocal = false)
        }

        /**
         * 加载视频资源并开始播放。
         *
         * 并行加载：播放地址 + 弹幕 + 字幕 + 蒙版 + 缩略图 + 分 P。
         */
        fun loadVideoWithResources() {
            val state = _uiState.value
            val aid = state.aid
            val cid = state.cid
            val epid = state.epid

            loadVideoJob?.cancel()
            // 快照当前请求序号：cancel 仅能中断仍停在挂起点的协程，
            // requestId 守卫覆盖已过最后挂起点、正在同步执行的窗口（见 [playRequestId]）
            val rid = playRequestId
            loadVideoJob =
                viewModelScope.launch(ioDispatcher) {
                    try {
                        resolveUrlsAndPlay(aid, cid, epid ?: 0, expectedRequestId = rid)
                        launch { updateVideoShot() }
                        launch { updateVideoPages() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.error(e) { "Loading video data error: $e" }
                        stopBufferingWatchdog()
                        val isDisconnected = appContext?.let { !NetworkUtil.isNetworkConnected(it) } ?: false
                        val errorType =
                            if (isDisconnected) {
                                PlayerErrorType.NetworkDisconnected
                            } else {
                                PlayerErrorType.SourceResolutionFailed
                            }
                        val errorMsg = if (isDisconnected) "网络连接已断开，请检查网络设置" else (e.message ?: "未知错误")
                        _uiState.update {
                            it.copy(
                                playerState =
                                    PlayerState.Error(
                                        message = errorMsg,
                                        type = errorType,
                                        canDowngradeQuality = canDowngradeQuality(),
                                    ),
                                isBuffering = false,
                            )
                        }
                    }
                }
        }

        private val bufferingTimeoutMs = 18_000L

        /**
         * 重试视频播放（用于网络异常恢复、超时或用户点击重试）。
         *
         * @param downgradeQuality 是否自动降级至更低画质重试（降低弱网带宽压力）
         */
        fun retryPlayback(downgradeQuality: Boolean = false) {
            val state = _uiState.value
            val aid = state.aid
            val cid = state.cid
            val epid = state.epid
            if (aid == 0L) return

            logger.info { "retryPlayback: aid=$aid, cid=$cid, downgradeQuality=$downgradeQuality" }

            // 记录发生错误前或当前的时间点，重试成功后恢复位置续播
            val currentMs =
                videoPlayer?.currentPosition?.takeIf { it > 0 }
                    ?: _seekerState.value.currentTime.takeIf { it > 0 }
                    ?: (state.lastPlayed.toLong() * 1000L)

            if (downgradeQuality) {
                val currentQn = state.mediaProfileState.qualityId
                val lowerQn =
                    state.availableQuality.keys
                        .filter { it < currentQn }
                        .maxOrNull()
                if (lowerQn != null) {
                    logger.info { "Downgrade quality from $currentQn to $lowerQn" }
                    _uiState.update {
                        it.copy(
                            mediaProfileState = it.mediaProfileState.copy(qualityId = lowerQn),
                        )
                    }
                }
            }

            // 重置 CDN 候选尝试下标
            cdnFallbackIndex = 0

            _uiState.update {
                it.copy(
                    playerState = PlayerState.Ready,
                    isBuffering = true,
                )
            }

            loadVideoJob?.cancel()
            val rid = playRequestId // 快照：覆盖 cancel 无法中断的同步执行窗口
            loadVideoJob =
                viewModelScope.launch(ioDispatcher) {
                    try {
                        resolveUrlsAndPlay(aid, cid, epid ?: 0, expectedRequestId = rid)
                        if (currentMs > 0) {
                            withContext(mainDispatcher) {
                                videoPlayer?.seekTo(currentMs)
                            }
                        }
                        launch { updateVideoShot() }
                        launch { updateVideoPages() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.error(e) { "Retry loading video data error: $e" }
                        val isDisconnected = appContext?.let { !NetworkUtil.isNetworkConnected(it) } ?: false
                        val errorType =
                            if (isDisconnected) {
                                PlayerErrorType.NetworkDisconnected
                            } else {
                                PlayerErrorType.Generic
                            }
                        val errorMsg =
                            if (isDisconnected) {
                                "网络连接已断开，请检查网络设置"
                            } else {
                                (e.message ?: "重试失败")
                            }
                        _uiState.update {
                            it.copy(
                                playerState =
                                    PlayerState.Error(
                                        message = errorMsg,
                                        type = errorType,
                                        canDowngradeQuality = canDowngradeQuality(),
                                    ),
                                isBuffering = false,
                            )
                        }
                    }
                }
        }

        /** 判断当前是否能够降级画质（存在比当前画质更低的候选画质）。 */
        fun canDowngradeQuality(): Boolean {
            val currentQn = _uiState.value.mediaProfileState.qualityId
            return _uiState.value.availableQuality.keys
                .any { it < currentQn }
        }

        private fun startBufferingWatchdog() {
            bufferingWatchdogJob?.cancel()
            bufferingWatchdogJob =
                viewModelScope.launch(mainDispatcher) {
                    delay(bufferingTimeoutMs)

                    // 双重确认：若底层播放器实际已在正常播放，平滑纠偏状态并退出看门狗，避免假阳性误报
                    if (videoPlayer?.isPlaying == true) {
                        logger.info { "Player is actually playing, dismissing buffering watchdog" }
                        _uiState.update { it.copy(isBuffering = false) }
                        return@launch
                    }

                    val currentState = _uiState.value.playerState
                    // 仅当依然处于缓冲中、且当前未处于结束或已有错误态时，才触发超时处理
                    if (_uiState.value.isBuffering &&
                        currentState != PlayerState.Ended &&
                        currentState !is PlayerState.Error
                    ) {
                        logger.warn { "Buffering watchdog timeout after ${bufferingTimeoutMs}ms" }
                        // 优先尝试切换下一个 CDN 节点
                        if (Prefs.autoSelectCdn && tryNextCdnFallback()) return@launch

                        val isDisconnected = appContext?.let { !NetworkUtil.isNetworkConnected(it) } ?: false
                        val errorType =
                            if (isDisconnected) {
                                PlayerErrorType.NetworkDisconnected
                            } else {
                                PlayerErrorType.Timeout
                            }
                        val errorMsg =
                            if (isDisconnected) {
                                "网络连接已断开，请检查网络设置"
                            } else {
                                "网络缓冲超时，请重试或降低画质"
                            }
                        _uiState.update {
                            it.copy(
                                playerState =
                                    PlayerState.Error(
                                        message = errorMsg,
                                        type = errorType,
                                        canDowngradeQuality = canDowngradeQuality(),
                                    ),
                                isBuffering = false,
                            )
                        }
                    }
                }
        }

        private fun stopBufferingWatchdog() {
            bufferingWatchdogJob?.cancel()
            bufferingWatchdogJob = null
        }

        /** 更新播放速度。 */
        fun updatePlaySpeed(
            speed: Float? = null,
            forceUpdate: Boolean = false,
        ) {
            val currentSpeed = _uiState.value.playSpeed
            val targetSpeed = speed ?: currentSpeed
            if (!forceUpdate && currentSpeed == targetSpeed) return
            _uiState.update { it.copy(playSpeed = targetSpeed) }
            videoPlayer?.speed = targetSpeed
        }

        /** 更新宽高比。 */
        fun updateVideoAspectRatio(ratio: VideoAspectRatio) {
            _uiState.update { it.copy(aspectRatio = ratio) }
        }

        /** 循环切换宽高比模式并弹出快捷提示。 */
        fun cycleVideoAspectRatio(): VideoAspectRatio {
            val entries = VideoAspectRatio.entries
            val currentIndex = entries.indexOf(_uiState.value.aspectRatio)
            val nextIndex = if (currentIndex in entries.indices) (currentIndex + 1) % entries.size else 0
            val nextRatio = entries[nextIndex]
            updateVideoAspectRatio(nextRatio)
            showShortcutTip("画面比例: ${nextRatio.displayName}")
            return nextRatio
        }

        /** 切换循环播放。 */
        fun toggleLoop() {
            _uiState.update { it.copy(isLooping = !it.isLooping) }
        }

        /**
         * 更新媒体格式（画质/编码/音轨）。
         *
         * 如果当前正在播放，会暂停、重新解析 URL、恢复进度后继续播放。
         */
        fun updateMediaProfile(action: MediaProfileSettingAction) {
            val old = _uiState.value.mediaProfileState
            val new =
                when (action) {
                    is MediaProfileSettingAction.SetQuality -> old.copy(qualityId = action.qualityId)
                    is MediaProfileSettingAction.SetVideoCodec -> old.copy(videoCodec = action.codec)
                    is MediaProfileSettingAction.SetAudio -> old.copy(audio = action.audio)
                }
            if (old == new) return

            // 用户手动切换，重置回退状态，避免误判为「已尝试」
            resetDecodeFallbackState()

            // 同步刷新该画质下的可用编码列表（编码菜单随画质联动）
            _uiState.update {
                it.copy(
                    mediaProfileState = new,
                    availableVideoCodec = codecsFor(new.qualityId),
                )
            }

            videoPlayer?.let { player ->
                // resolveMediaUrls 在开启自动选源时会做测速（挂起），需放入协程
                viewModelScope.launch {
                    player.pause()
                    val currentPosition = player.currentPosition
                    val mediaUrls = resolveMediaUrls(new.qualityId, new.videoCodec, new.audio)
                    if (mediaUrls != null) {
                        player.playUrl(mediaUrls.videoUrl, mediaUrls.audioUrl)
                        player.prepare()
                        if (currentPosition > 0) player.seekTo(currentPosition)
                        player.start()
                    }
                }
            }
        }

        // ── 解码回退 ──────────────────────────────────────────────

        /** 清除解码回退状态（切集 / 手动切换媒体格式时调用）。 */
        private fun resetDecodeFallbackState() {
            attemptedDecodeProfiles.clear()
        }

        /**
         * 处理「当前编码本机解码不了」：按候选顺序回退到下一个未尝试的组合并重播。
         *
         * 每次回退 toast 提示用户；候选组合（画质 × 编码）被穷尽后上报播放错误。
         * 由于每个组合只会被尝试一次（[attemptedDecodeProfiles] 去重），
         * 而候选空间有限，循环必然终止，无需额外次数上限。
         */
        private suspend fun handleDecodeUnsupported() {
            val state = _uiState.value
            val current = state.mediaProfileState
            attemptedDecodeProfiles.add(profileKey(current.qualityId, current.videoCodec))

            val next = nextDecodeCandidate(current)
            if (next == null) {
                failPlayback("解码器不支持该视频")
                return
            }

            val qualityName = Resolution.fromCode(next.quality).displayName
            val codecName = next.codec.displayName
            _uiEffect.emit(PlayerUiEffect.ShowToast("当前编码不受支持，正在回退到 $qualityName · $codecName"))

            val urls = resolveMediaUrls(next.quality, next.codec, current.audio)
            val player =
                videoPlayer ?: run {
                    failPlayback("播放器未初始化")
                    return
                }
            if (urls == null) {
                failPlayback("视频源解析失败")
                return
            }

            val position = player.currentPosition
            _uiState.update {
                it.copy(
                    mediaProfileState =
                        it.mediaProfileState.copy(
                            qualityId = next.quality,
                            videoCodec = next.codec,
                        ),
                    availableVideoCodec = codecsFor(next.quality),
                    isBuffering = true,
                )
            }
            player.pause()
            player.playUrl(urls.videoUrl, urls.audioUrl)
            player.prepare()
            if (position > 0) player.seekTo(position)
            player.start()
        }

        /**
         * 计算下一个可回退的「画质 + 编码」组合。
         *
         * 优先返回本机判定可解码且未尝试过的组合；若能力判定认为全部不可解码，
         * 则退而求其次返回任意未尝试过的组合（能力判定可能因厂商实现而偏差）。
         */
        private fun nextDecodeCandidate(current: MediaProfileState): PlaybackCandidate? {
            val data = playData ?: return null
            val qualities = orderQualities(data.dashVideos.map { it.quality }, Prefs.defaultQuality.code)
            val codecOrder =
                listOf(
                    Prefs.defaultVideoCodec,
                    VideoCodec.HEVC,
                    VideoCodec.AV1,
                    VideoCodec.AVC,
                    VideoCodec.DVH1,
                ).distinct()

            // 按画质序 × 编码序生成候选，排除当前项与已尝试项；
            // requireDecodable=true 时再排除本机判定不可解码的项
            fun filteredCandidates(requireDecodable: Boolean): List<PlaybackCandidate> =
                qualities.flatMap { quality ->
                    val available = codecsFor(quality).toSet()
                    codecOrder
                        .filter { it in available }
                        .mapNotNull { codec ->
                            if (quality == current.qualityId && codec == current.videoCodec) return@mapNotNull null
                            if (profileKey(quality, codec) in attemptedDecodeProfiles) return@mapNotNull null
                            if (requireDecodable) {
                                val track = trackFor(quality, codec) ?: return@mapNotNull null
                                val decodable =
                                    videoCapabilityProvider.isDecodable(
                                        VideoDecodeProfile(
                                            codec = codec,
                                            width = track.width,
                                            height = track.height,
                                            frameRate = track.frameRate.toFloatOrNull(),
                                            codecs = track.codecs,
                                        ),
                                    )
                                if (!decodable) return@mapNotNull null
                            }
                            PlaybackCandidate(quality, codec)
                        }
                }

            return filteredCandidates(requireDecodable = true).firstOrNull()
                ?: filteredCandidates(requireDecodable = false).firstOrNull()
        }

        /** 置播放错误状态。 */
        private fun failPlayback(message: String) {
            _uiState.update {
                it.copy(
                    playerState = PlayerState.Error(message),
                    isBuffering = false,
                )
            }
        }

        /** 「画质|编码」组合键。 */
        private fun profileKey(
            quality: Int,
            codec: VideoCodec,
        ): String = "$quality|${codec.name}"

        // ── 私有方法 ──────────────────────────────────────────────

        private suspend fun resolveUrlsAndPlay(
            aid: Long,
            cid: Long,
            epid: Int = 0,
            expectedRequestId: Long? = null,
        ) {
            try {
                val mediaUrls = fetchMediaUrls(aid, cid, epid)
                // requestId 守卫：若调用方传入快照，则比对当前 playRequestId；
                // 不等说明已有新请求，cancel 可能未能及时中断本协程（已过最后挂起点），此处兜底丢弃
                if (expectedRequestId != null && expectedRequestId != playRequestId) return
                withContext(mainDispatcher) { executePlayback(mediaUrls) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(e) { "Failed to load media: ${e.message}" }
                throw IllegalStateException(e.message, e)
            }
        }

        private suspend fun fetchMediaUrls(
            aid: Long,
            cid: Long,
            epid: Int,
        ): MediaUrls {
            val config = loadPlaybackConfig(aid, cid, epid)
            return resolveMediaUrls(config.qn, config.codec, config.audio)
                ?: throw IllegalStateException("视频源解析失败")
        }

        private suspend fun loadPlaybackConfig(
            aid: Long,
            cid: Long,
            epid: Int = 0,
        ): PlaybackConfig {
            val apiType = getApiType()
            val playData = fetchPlayData(aid, cid, epid, apiType)
            this.playData = playData

            val resolutionMap =
                playData.dashVideos.associate { video ->
                    video.quality to Resolution.fromCode(video.quality).name
                }

            val availableAudioList =
                buildList {
                    addAll(playData.dashAudios.map { Audio.fromCode(it.codecId) })
                    playData.dolby?.let { add(Audio.fromCode(it.codecId)) }
                    playData.flac?.let { add(Audio.fromCode(it.codecId)) }
                }.distinct()

            val requestedQualityId = calculateTargetQuality(resolutionMap.keys, Prefs.defaultQuality.code)
            // 能力感知选流：目标画质优先、逐档降级；同档按编码偏好，取第一个本机可解码的组合
            val candidate = pickProfile(requestedQualityId)
            val targetQualityId = candidate?.quality ?: requestedQualityId
            val availableCodecs = codecsFor(targetQualityId)
            val targetCodec =
                candidate?.codec
                    ?: Prefs.defaultVideoCodec.takeIf { it in availableCodecs }
                    ?: availableCodecs.minByOrNull { it.ordinal }
            val targetAudio = calculateTargetAudio(availableAudioList, Prefs.defaultAudio)

            _uiState.update {
                it.copy(
                    availableQuality = resolutionMap,
                    availableVideoCodec = availableCodecs,
                    availableAudio = availableAudioList,
                    mediaProfileState =
                        it.mediaProfileState.copy(
                            qualityId = targetQualityId,
                            videoCodec = targetCodec ?: VideoCodec.AVC,
                            audio = targetAudio,
                        ),
                )
            }

            if (playData.needPay) startShowPreviewTipCountdown()

            return PlaybackConfig(qn = targetQualityId, codec = targetCodec, audio = targetAudio)
        }

        private suspend fun fetchPlayData(
            aid: Long,
            cid: Long,
            epid: Int,
            apiType: ApiType,
        ): PlayData =
            if (_uiState.value.fromSeason) {
                videoPlayRepository.getPgcPlayData(
                    aid = aid,
                    cid = cid,
                    epid = epid,
                    preferCodec =
                        Prefs.defaultVideoCodec.let {
                            when (it) {
                                VideoCodec.AVC -> dev.frost819.newbv.biliapi.entity.CodeType.Code264
                                VideoCodec.HEVC -> dev.frost819.newbv.biliapi.entity.CodeType.Code265
                                VideoCodec.AV1 -> dev.frost819.newbv.biliapi.entity.CodeType.CodeAv1
                                else -> dev.frost819.newbv.biliapi.entity.CodeType.NoCode
                            }
                        },
                    preferApiType = apiType,
                )
            } else {
                videoPlayRepository.getPlayData(aid = aid, cid = cid, preferApiType = apiType)
            }

        private fun calculateTargetQuality(
            available: Set<Int>,
            default: Int,
        ): Int {
            if (available.contains(default)) return default
            val sorted = available.sorted()
            return sorted.findLast { it <= default } ?: sorted.firstOrNull() ?: 0
        }

        private fun calculateTargetAudio(
            available: List<Audio>,
            default: Audio,
        ): Audio {
            if (available.contains(default)) return default
            return when {
                default == Audio.ADolbyAtoms && available.contains(Audio.AHiRes) -> Audio.AHiRes
                default == Audio.AHiRes && available.contains(Audio.ADolbyAtoms) -> Audio.ADolbyAtoms
                available.contains(Audio.A192K) -> Audio.A192K
                available.contains(Audio.A132K) -> Audio.A132K
                available.contains(Audio.A64K) -> Audio.A64K
                else -> available.firstOrNull() ?: Audio.A132K
            }
        }

        /** 指定画质下的可用编码（对当前 [playData] 取，空播放数据返回空）。 */
        private fun codecsFor(qualityId: Int): List<VideoCodec> =
            playData?.let { collectCodecs(it, qualityId) } ?: emptyList()

        /** 查找指定画质 + 编码的 DASH 流（对当前 [playData] 取）。 */
        private fun trackFor(
            quality: Int,
            codec: VideoCodec,
        ): DashVideo? = playData?.let { findTrack(it, quality, codec) }

        /** 能力感知选流（对当前 [playData] 取）。 */
        private fun pickProfile(requestedQualityId: Int): PlaybackCandidate? =
            playData?.let {
                pickDecodableProfile(
                    data = it,
                    requestedQualityId = requestedQualityId,
                    preferredCodec = Prefs.defaultVideoCodec,
                    capabilityProvider = videoCapabilityProvider,
                )
            }

        private suspend fun resolveMediaUrls(
            qn: Int? = null,
            codec: VideoCodec? = null,
            audio: Audio? = null,
        ): MediaUrls? {
            val data = playData ?: return null
            val state = _uiState.value
            val targetQn = qn ?: state.mediaProfileState.qualityId
            val targetCodec = codec ?: state.mediaProfileState.videoCodec
            val targetAudio = audio ?: state.mediaProfileState.audio

            // 优先按目标画质 + 目标编码匹配（Web 用 codecs 串，App 退用 codecId），
            // 再退到同画质任意流，最后才全局兜底。
            val foundVideo =
                data.dashVideos.firstOrNull { it.quality == targetQn && trackMatchesCodec(it, targetCodec) }
                    ?: data.dashVideos.firstOrNull { it.quality == targetQn }
                    ?: data.dashVideos.firstOrNull()
                    ?: return null

            val videoUrls = mutableListOf<String?>()
            videoUrls.add(foundVideo.baseUrl)
            videoUrls.addAll(foundVideo.backUrl)

            val audioItem =
                data.dashAudios.find { it.codecId == targetAudio.code }
                    ?: data.dolby.takeIf { it?.codecId == targetAudio.code }
                    ?: data.flac.takeIf { it?.codecId == targetAudio.code }
                    ?: data.dashAudios.minByOrNull { it.codecId }

            val audioUrls = mutableListOf<String>()
            audioItem?.baseUrl?.let { audioUrls.add(it) }
            audioUrls.addAll(audioItem?.backUrl ?: emptyList())

            val videoCandidates = officialCdnCandidates(videoUrls.filterNotNull())
            val audioCandidates = officialCdnCandidates(audioUrls)

            // 开启自动选源时对候选测速排序（结果按 host 缓存），否则沿用原有顺序
            videoCdnCandidates =
                if (Prefs.autoSelectCdn) cdnSelector.rank(videoCandidates) else videoCandidates
            audioCdnCandidates =
                if (Prefs.autoSelectCdn && audioCandidates.isNotEmpty()) {
                    cdnSelector.rank(audioCandidates)
                } else {
                    audioCandidates
                }
            cdnFallbackIndex = 0

            val videoUrl = videoCdnCandidates.firstOrNull() ?: return null
            val audioUrl = audioCdnCandidates.firstOrNull()

            _uiState.update { it.copy(videoHeight = foundVideo.height, videoWidth = foundVideo.width) }
            return MediaUrls(videoUrl, audioUrl)
        }

        private fun executePlayback(mediaUrls: MediaUrls) {
            val player =
                videoPlayer ?: run {
                    logger.error { "VideoPlayer is not initialized!" }
                    return
                }
            _uiState.update { it.copy(currentCdnUrl = mediaUrls.videoUrl) }
            player.playUrl(mediaUrls.videoUrl, mediaUrls.audioUrl)
            player.prepare()
            player.start()
            startBufferingWatchdog()
        }

        private suspend fun updateVideoShot() {
            val state = _uiState.value
            runSuspendCatching {
                val shot =
                    videoPlayRepository.getVideoShot(
                        aid = state.aid,
                        cid = state.cid,
                        preferApiType = getApiType(),
                    )
                _uiState.update { it.copy(videoShot = shot) }
            }.onFailure { logger.warn { "Load video shot failed: $it" } }
        }

        private suspend fun updateVideoPages() {
            videoInfoRepository.updateUgcPages(getApiType())
        }

        private fun syncProgress(
            scope: CoroutineScope,
            updateLocal: Boolean = true,
            isDetaching: Boolean = false,
        ) {
            val player = videoPlayer ?: return
            val state = _uiState.value
            val currentTime = (player.currentPosition.coerceAtLeast(0) / 1000).toInt()
            val totalTime = (player.duration.coerceAtLeast(0) / 1000).toInt()
            val reportTime =
                if (totalTime > 0 && currentTime >= totalTime) {
                    -1
                } else {
                    currentTime
                }

            if (updateLocal) {
                videoInfoRepository.updateHistory(reportTime, state.cid)
            }

            if (!Prefs.incognitoMode) {
                heartbeatJob?.cancel()
                heartbeatJob =
                    scope.launch(ioDispatcher) {
                        try {
                            if (isDetaching) {
                                withTimeout(PlayerConstants.HEARTBEAT_DETACH_TIMEOUT_MS) {
                                    uploadHistory(state, reportTime)
                                }
                            } else {
                                uploadHistory(state, reportTime)
                            }
                        } catch (e: Exception) {
                            logger.warn { "Failed to upload history: $e" }
                        }
                    }
            }
        }

        private suspend fun uploadHistory(
            state: PlayerUiState,
            time: Int,
        ) {
            try {
                val apiType = getApiType()
                if (!state.fromSeason) {
                    videoPlayRepository.sendHeartbeat(
                        aid = state.aid,
                        cid = state.cid,
                        time = time,
                        preferApiType = apiType,
                    )
                } else {
                    videoPlayRepository.sendHeartbeat(
                        aid = state.aid,
                        cid = state.cid,
                        time = time,
                        type = HeartbeatVideoType.Season,
                        subType = state.subType,
                        epid = state.epid,
                        seasonId = state.seasonId,
                        preferApiType = apiType,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn { "Send heartbeat failed: $e" }
            }
        }

        private fun seekToLastPlayed() {
            // 历史接口和 UiState 以秒保存进度，播放器 seek API 使用毫秒。
            val time = _uiState.value.lastPlayed.toLong() * 1000L
            videoPlayer?.seekTo(time)
            _uiState.update { it.copy(showBackToStart = true) }
            backToStartCountdownJob?.cancel()
            backToStartCountdownJob =
                viewModelScope.launch {
                    delay(PlayerConstants.COUNTDOWN_DURATION_MS)
                    _uiState.update { it.copy(showBackToStart = false) }
                }
        }

        private fun startSeekerUpdater() {
            if (seekerUpdateJob?.isActive == true) return
            seekerUpdateJob =
                viewModelScope.launch(mainDispatcher) {
                    while (isActive) {
                        updateSeekerState()
                        delay(PlayerConstants.SEEKER_UPDATE_INTERVAL_MS)
                    }
                }
        }

        private fun stopSeekerUpdater() {
            seekerUpdateJob?.cancel()
            seekerUpdateJob = null
        }

        /**
         * 启动调试信息轮询（仅 [Prefs.showPlayerDebugInfo] 开启时）。
         *
         * 独立于 seekerUpdater，以 500ms 间隔运行，避免无谓开销。
         */
        private fun startDebugInfoUpdater() {
            if (!Prefs.showPlayerDebugInfo) return
            if (debugInfoUpdateJob?.isActive == true) return
            debugInfoUpdateJob =
                viewModelScope.launch(mainDispatcher) {
                    while (isActive) {
                        val player = videoPlayer ?: break
                        _seekerState.update { it.copy(debugInfo = player.debugInfo) }
                        delay(500)
                    }
                }
        }

        private fun stopDebugInfoUpdater() {
            debugInfoUpdateJob?.cancel()
            debugInfoUpdateJob = null
        }

        private fun updateSeekerState() {
            val player = videoPlayer ?: return
            _seekerState.update {
                it.copy(
                    totalDuration = player.duration.coerceAtLeast(0L),
                    currentTime = player.currentPosition.coerceAtLeast(0L),
                    bufferedPercentage = player.bufferedPercentage,
                )
            }
        }

        private fun startClockUpdater() {
            clockUpdateJob?.cancel()
            clockUpdateJob =
                viewModelScope.launch(mainDispatcher) {
                    while (isActive) {
                        val cal = Calendar.getInstance()
                        _uiState.update {
                            it.copy(
                                clock = Pair(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE)),
                            )
                        }
                        delay(PlayerConstants.CLOCK_UPDATE_INTERVAL_MS)
                    }
                }
        }

        /**
         * 过滤出官方 CDN 候选地址。
         *
         * 过滤掉 mcdn/szbdyd/IP 地址的 URL，优先使用官方 CDN；若全部被过滤则回退原列表。
         */
        private fun officialCdnCandidates(urls: List<String>): List<String> {
            val filtered =
                urls
                    .filter { !it.contains(".mcdn.bilivideo.") }
                    .filter { !it.contains(".szbdyd.com") }
                    .filter {
                        !Regex(
                            "^(https?://)?(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}(:\\d{1,5})?)(/.*)?(\\?.*)?$",
                        ).matches(it)
                    }
            return filtered.ifEmpty { urls }
        }

        /**
         * 尝试切换到下一个候选 CDN 地址重播。
         *
         * 仅在开启自动选源且仍有未尝试的候选时生效。保留当前播放位置，
         * 切换成功返回 `true`，无候选可用返回 `false`（由调用方上报错误）。
         */
        private fun tryNextCdnFallback(): Boolean {
            val player = videoPlayer ?: return false
            val nextIndex = cdnFallbackIndex + 1
            val videoUrl = videoCdnCandidates.getOrNull(nextIndex) ?: return false
            cdnFallbackIndex = nextIndex
            val audioUrl = audioCdnCandidates.firstOrNull()
            val position = player.currentPosition
            logger.info { "CDN fallback #$nextIndex -> $videoUrl" }
            _uiState.update { it.copy(isBuffering = true, currentCdnUrl = videoUrl) }
            player.playUrl(videoUrl, audioUrl)
            player.prepare()
            if (position > 0) player.seekTo(position)
            player.start()
            startBufferingWatchdog()
            return true
        }

        private fun findNextPlayTarget(): NextPlayTarget? {
            val state = _uiState.value
            val videoList = videoInfoRepository.videoListFor(state.aid)
            val index = videoList.indexOfFirst { it.aid == state.aid }
            if (index == -1) return null

            val current = videoList.getOrNull(index)
            if (current?.ugcPages?.isNotEmpty() == true) {
                val innerIndex = current.ugcPages.indexOfFirst { it.cid == state.cid }
                if (innerIndex != -1 && innerIndex + 1 < current.ugcPages.size) {
                    return NextPlayTarget.UgcPage(current, current.ugcPages[innerIndex + 1])
                }
            }
            if (index + 1 < videoList.size) return NextPlayTarget.VideoItem(videoList[index + 1])
            return null
        }

        private fun findPreviousPlayTarget(): NextPlayTarget? {
            val state = _uiState.value
            val videoList = videoInfoRepository.videoListFor(state.aid)
            val index = videoList.indexOfFirst { it.aid == state.aid }
            if (index == -1) return null

            val current = videoList.getOrNull(index)
            if (current?.ugcPages?.isNotEmpty() == true) {
                val innerIndex = current.ugcPages.indexOfFirst { it.cid == state.cid }
                if (innerIndex > 0) return NextPlayTarget.UgcPage(current, current.ugcPages[innerIndex - 1])
            }
            if (index > 0) {
                val prev = videoList[index - 1]
                val prevLastPage = prev.ugcPages?.lastOrNull()
                return if (prevLastPage != null) {
                    NextPlayTarget.UgcPage(prev, prevLastPage)
                } else {
                    NextPlayTarget.VideoItem(prev)
                }
            }
            return null
        }

        private fun resolveNextPlayOverlayInfo(target: NextPlayTarget): NextPlayOverlayInfo =
            when (target) {
                is NextPlayTarget.UgcPage -> {
                    val currentDetails = videoInfoRepository.videoDetail.value
                    NextPlayOverlayInfo(
                        title = target.title,
                        cover = currentDetails?.cover,
                        author = _uiState.value.authorName,
                        isEpisode = true,
                    )
                }
                is NextPlayTarget.VideoItem -> {
                    val isNextEp =
                        _uiState.value.isPgc ||
                            videoInfoRepository
                                .videoListFor(_uiState.value.aid)
                                .any { it.aid == target.video.aid }
                    val related = videoInfoRepository.relatedVideos.value.firstOrNull { it.aid == target.video.aid }
                    val currentDetails = videoInfoRepository.videoDetail.value
                    val cover =
                        related?.cover ?: if (target.video.aid == _uiState.value.aid) currentDetails?.cover else null
                    val author = related?.author?.name ?: _uiState.value.authorName
                    NextPlayOverlayInfo(
                        title = target.title,
                        cover = cover,
                        author = author,
                        isEpisode = isNextEp,
                    )
                }
            }

        private fun startNextEpisodeCountdown(target: NextPlayTarget) {
            playNextCountdownJob?.cancel()
            val overlayInfo = resolveNextPlayOverlayInfo(target)
            playNextCountdownJob =
                viewModelScope.launch {
                    try {
                        _uiState.update {
                            it.copy(
                                showSkipToNextEp = true,
                                nextPlayInfo = overlayInfo,
                                nextPlayCountdownSec = 5,
                            )
                        }
                        for (sec in 4 downTo 1) {
                            delay(1000L)
                            _uiState.update { it.copy(nextPlayCountdownSec = sec) }
                        }
                        delay(1000L)
                        playNextTarget(target)
                    } finally {
                        // 仅在协程正常完成（非外部取消）时清理 UI 状态。
                        // 外部取消方（playNextNow/cancelPlayNext 等）已自行重置状态。
                        if (coroutineContext[Job]?.isCancelled != true) {
                            _uiState.update {
                                it.copy(
                                    showSkipToNextEp = false,
                                    nextPlayInfo = null,
                                    nextPlayCountdownSec = 0,
                                )
                            }
                        }
                    }
                }
        }

        private fun startShowPreviewTipCountdown() {
            previewTipCountdownJob?.cancel()
            previewTipCountdownJob =
                viewModelScope.launch {
                    _uiState.update { it.copy(showPreviewTip = true) }
                    delay(PlayerConstants.COUNTDOWN_DURATION_MS)
                    _uiState.update { it.copy(showPreviewTip = false) }
                }
        }

        private fun playNextTarget(target: NextPlayTarget) {
            when (target) {
                is NextPlayTarget.UgcPage ->
                    playNewVideo(
                        VideoListItem(
                            aid = target.parentVideo.aid,
                            cid = target.page.cid,
                            title = target.title,
                            ugcPages = target.parentVideo.ugcPages,
                        ),
                    )
                is NextPlayTarget.VideoItem ->
                    playNewVideo(
                        VideoListItem(
                            aid = target.video.aid,
                            cid = target.video.cid,
                            title = target.title,
                            epid = target.video.epid,
                            seasonId = target.video.seasonId,
                            ugcPages = target.video.ugcPages,
                        ),
                    )
            }
        }

        /** 统一取消播放相关的倒计时和提示任务。 */
        private fun cancelPlaybackScopedJobs() {
            // cid!=0 路径的资源加载协程持有旧视频 aid/cid，切集时必须取消：
            // 若不取消，旧协程完成 fetchMediaUrls 后将以过期结果调用 executePlayback（播错视频）。
            // requestId 快照守卫是第二道保险，覆盖 cancel 尚未生效的同步执行窗口（见 [playRequestId]）。
            loadVideoJob?.cancel()
            backToStartCountdownJob?.cancel()
            playNextCountdownJob?.cancel()
            shortcutTipJob?.cancel()
            previewTipCountdownJob?.cancel()
            // cid==0 的详情协程持有旧 newVideo 引用，切集/卸载时必须取消，避免陈旧的资源加载
            deferredDetailJob?.cancel()
            // cid!=0 的详情协程同样持有旧 newVideo 引用，必须取消，避免以过期进度覆盖 lastPlayed
            detailJob?.cancel()
        }

        /** 将 DataApiType 映射为 bili-api 的 ApiType。 */
        private fun getApiType(): ApiType = if (Prefs.apiType == DataApiType.App) ApiType.App else ApiType.Web

        private sealed interface NextPlayTarget {
            val title: String

            data class UgcPage(
                val parentVideo: VideoListItem,
                val page: VideoPage,
            ) : NextPlayTarget {
                override val title: String = page.title
            }

            data class VideoItem(
                val video: VideoListItem,
            ) : NextPlayTarget {
                override val title: String = video.title
            }
        }

        private data class PlaybackConfig(
            val qn: Int,
            val codec: VideoCodec?,
            val audio: Audio,
        )

        private data class MediaUrls(
            val videoUrl: String,
            val audioUrl: String?,
        )

        override fun onCleared() {
            super.onCleared()
            detachPlayer()
        }
    }
