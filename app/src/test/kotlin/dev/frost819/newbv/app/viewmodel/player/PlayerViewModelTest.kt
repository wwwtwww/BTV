package dev.frost819.newbv.app.viewmodel.player

import androidx.compose.runtime.MutableState
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.frost819.newbv.app.data.VideoInfoRepository
import dev.frost819.newbv.app.data.VideoSharedState
import dev.frost819.newbv.app.entity.player.VideoAspectRatio
import dev.frost819.newbv.app.entity.player.VideoListItem
import dev.frost819.newbv.app.ui.action.player.MediaProfileSettingAction
import dev.frost819.newbv.app.ui.state.player.MediaProfileState
import dev.frost819.newbv.app.ui.state.player.NextPlayOverlayInfo
import dev.frost819.newbv.app.ui.state.player.PlayerErrorType
import dev.frost819.newbv.app.ui.state.player.PlayerState
import dev.frost819.newbv.app.ui.state.player.PlayerUiEffect
import dev.frost819.newbv.app.ui.state.player.PlayerUiState
import dev.frost819.newbv.app.util.VideoCapabilityProvider
import dev.frost819.newbv.biliapi.entity.DashVideo
import dev.frost819.newbv.biliapi.entity.PlayData
import dev.frost819.newbv.biliapi.entity.user.Author
import dev.frost819.newbv.biliapi.entity.video.RelatedVideo
import dev.frost819.newbv.biliapi.entity.video.VideoDetail
import dev.frost819.newbv.biliapi.repositories.AuthRepository
import dev.frost819.newbv.biliapi.repositories.CoinRepository
import dev.frost819.newbv.biliapi.repositories.FavoriteRepository
import dev.frost819.newbv.biliapi.repositories.LikeRepository
import dev.frost819.newbv.biliapi.repositories.OneClickTripleActionRepository
import dev.frost819.newbv.biliapi.repositories.VideoPlayRepository
import dev.frost819.newbv.data.datastore.ActionAfterPlay
import dev.frost819.newbv.data.datastore.Audio
import dev.frost819.newbv.data.datastore.PlaySpeed
import dev.frost819.newbv.data.datastore.Prefs
import dev.frost819.newbv.data.datastore.Resolution
import dev.frost819.newbv.data.datastore.VideoCodec
import dev.frost819.newbv.player.AbstractVideoPlayer
import dev.frost819.newbv.player.CdnSelector
import dev.frost819.newbv.player.VideoPlayerListener
import dev.frost819.newbv.player.impl.exo.ExoPlayerFactory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds
import dev.frost819.newbv.data.datastore.ApiType as DataApiType

/**
 * [PlayerViewModel] 的单元测试。
 *
 * 验证播放器状态管理、播放控制、切集逻辑、播放结束动作、
 * 监听器回调等核心功能。
 *
 * 使用 MockK mock 所有 Repository 和播放器实例，
 * Prefs 通过 mockkObject 模拟。videoPlayer 和 videoPlayerListener
 * 通过反射设置/获取（因为它们有 private setter / 是 private 字段）。
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlayerViewModelTest {
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var applicationScope: CoroutineScope

    private lateinit var videoPlayRepository: VideoPlayRepository
    private lateinit var videoInfoRepository: VideoInfoRepository
    private lateinit var authRepository: AuthRepository
    private lateinit var exoPlayerFactory: ExoPlayerFactory
    private lateinit var videoCapabilityProvider: VideoCapabilityProvider
    private lateinit var likeRepository: LikeRepository
    private lateinit var coinRepository: CoinRepository
    private lateinit var favoriteRepository: FavoriteRepository
    private lateinit var oneClickTripleActionRepository: OneClickTripleActionRepository
    private lateinit var cdnSelector: CdnSelector
    private lateinit var viewModel: PlayerViewModel
    private lateinit var mockPlayer: AbstractVideoPlayer

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        applicationScope = CoroutineScope(SupervisorJob() + testDispatcher)

        videoPlayRepository = mockk(relaxed = true)
        videoInfoRepository = mockk(relaxed = true)
        authRepository = mockk(relaxed = true)
        exoPlayerFactory = mockk()
        videoCapabilityProvider = mockk()
        every { videoCapabilityProvider.isDecodable(any()) } returns true
        likeRepository = mockk(relaxed = true)
        coinRepository = mockk(relaxed = true)
        favoriteRepository = mockk(relaxed = true)
        oneClickTripleActionRepository = mockk(relaxed = true)
        cdnSelector = mockk(relaxed = true)

        mockkObject(Prefs)
        every { Prefs.apiType } returns DataApiType.Web
        every { Prefs.defaultQuality } returns Resolution.R1080P
        every { Prefs.defaultVideoCodec } returns VideoCodec.AVC
        every { Prefs.defaultAudio } returns Audio.A192K
        every { Prefs.incognitoMode } returns true
        every { Prefs.actionAfterPlay } returns ActionAfterPlay.Pause
        every { Prefs.defaultPlaySpeed } returns PlaySpeed.X1
        every { Prefs.enableFfmpegAudioRenderer } returns false
        every { Prefs.enableSoftwareVideoDecoder } returns false
        every { Prefs.autoSelectCdn } returns false

        mockPlayer = mockk(relaxed = true)

        every { videoInfoRepository.videoList } returns MutableStateFlow(emptyList())
        every { videoInfoRepository.relatedVideos } returns MutableStateFlow(emptyList())
        every { videoInfoRepository.videoDetail } returns MutableStateFlow(null)
        every { videoInfoRepository.videoSharedState } returns MutableStateFlow(null)

        viewModel =
            PlayerViewModel(
                videoPlayRepository = videoPlayRepository,
                videoInfoRepository = videoInfoRepository,
                authRepository = authRepository,
                exoPlayerFactory = exoPlayerFactory,
                videoCapabilityProvider = videoCapabilityProvider,
                likeRepository = likeRepository,
                coinRepository = coinRepository,
                favoriteRepository = favoriteRepository,
                oneClickTripleActionRepository = oneClickTripleActionRepository,
                cdnSelector = cdnSelector,
                ioDispatcher = testDispatcher,
                applicationScope = applicationScope,
            )
    }

    @AfterEach
    fun tearDown() {
        runCatching { applicationScope.cancel() }
        runCatching { viewModel.viewModelScope.cancel() }
        unmockkObject(Prefs)
        Dispatchers.resetMain()
    }

    /**
     * 使用 [testDispatcher] 执行协程测试，并在结束时强制取消 [viewModel] 与 [applicationScope]，
     * 防止断言失败提前退出时，后台无限循环（如时钟/在线人数轮询）阻塞 `runTest` 调度器。
     */
    private fun runPlayerTest(block: suspend TestScope.() -> Unit) =
        runTest(testDispatcher, timeout = 10.seconds) {
            try {
                block()
            } finally {
                runCatching { viewModel.viewModelScope.cancel() }
                runCatching { applicationScope.cancel() }
            }
        }

    // ── Helpers ──────────────────────────────────────────────

    /**
     * Set the videoPlayer field via reflection.
     *
     * videoPlayer is `var by mutableStateOf(null) private set`,
     * so we access the Compose delegate field and set its value directly.
     */
    private fun setVideoPlayer(player: AbstractVideoPlayer?) {
        val field = PlayerViewModel::class.java.getDeclaredField("videoPlayer${'$'}delegate")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val delegate = field.get(viewModel) as MutableState<AbstractVideoPlayer?>
        delegate.value = player
    }

    /**
     * Get the private videoPlayerListener field via reflection.
     *
     * The listener is a `private val` anonymous object implementing [VideoPlayerListener].
     */
    private fun getVideoPlayerListener(): VideoPlayerListener {
        val field = PlayerViewModel::class.java.getDeclaredField("videoPlayerListener")
        field.isAccessible = true
        return field.get(viewModel) as VideoPlayerListener
    }

    /**
     * Update _uiState directly via reflection, for test setup.
     */
    private fun updateUiState(transform: (PlayerUiState) -> PlayerUiState) {
        val field = PlayerViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val state = field.get(viewModel) as MutableStateFlow<PlayerUiState>
        state.value = transform(state.value)
    }

    // ── init tests ───────────────────────────────────────────

    @Test
    fun `init sets uiState with correct values`() {
        // init's state update is synchronous; no runTest needed to avoid
        // the infinite clock updater coroutine hanging runTest's scheduler drain
        viewModel.init(
            aid = 100L,
            cid = 200L,
            epid = 300,
            title = "Test Video",
            lastPlayed = 60,
            fromSeason = false,
            subType = 0,
            seasonId = 0,
            authorMid = 999L,
            authorName = "TestUP",
        )

        val state = viewModel.uiState.value
        assertThat(state.aid).isEqualTo(100L)
        assertThat(state.cid).isEqualTo(200L)
        assertThat(state.epid).isEqualTo(300)
        assertThat(state.title).isEqualTo("Test Video")
        assertThat(state.lastPlayed).isEqualTo(60)
        assertThat(state.fromSeason).isFalse()
        assertThat(state.authorMid).isEqualTo(999L)
        assertThat(state.authorName).isEqualTo("TestUP")
    }

    @Test
    fun `init with zero epid sets epid to null`() {
        viewModel.init(
            aid = 1L,
            cid = 2L,
            epid = 0,
            title = "Test",
            lastPlayed = 0,
            fromSeason = false,
            subType = 0,
            seasonId = 0,
            authorName = "UP",
        )

        assertThat(viewModel.uiState.value.epid).isNull()
    }

    @Test
    fun `init with null epid keeps epid null`() {
        viewModel.init(
            aid = 1L,
            cid = 2L,
            epid = null,
            title = "Test",
            lastPlayed = 0,
            fromSeason = false,
            subType = 0,
            seasonId = 0,
            authorName = "UP",
        )

        assertThat(viewModel.uiState.value.epid).isNull()
    }

    // ── togglePlayPause tests ────────────────────────────────

    @Test
    fun `togglePlayPause pauses when playing`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            every { mockPlayer.isPlaying } returns true

            viewModel.togglePlayPause()

            verify { mockPlayer.pause() }
        }

    @Test
    fun `togglePlayPause starts when paused`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            every { mockPlayer.isPlaying } returns false

            viewModel.togglePlayPause()

            verify { mockPlayer.start() }
        }

    @Test
    fun `togglePlayPause does nothing when player is null`() =
        runPlayerTest {
            viewModel.togglePlayPause()
        }

    // ── seekToTime test ──────────────────────────────────────

    @Test
    fun `seekToTime updates seekerState`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)

            viewModel.seekToTime(5000L)

            verify { mockPlayer.seekTo(5000L) }
            assertThat(viewModel.seekerState.value.currentTime).isEqualTo(5000L)
        }

    // ── backToStart test ─────────────────────────────────────

    @Test
    fun `backToStart seeks to 0 and clears showBackToStart`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            updateUiState { it.copy(showBackToStart = true) }

            viewModel.backToStart()

            verify { mockPlayer.seekTo(0) }
            assertThat(viewModel.uiState.value.showBackToStart).isFalse()
        }

    // ── playNewVideo tests ──────────────────────────────────

    @Test
    fun `playNewVideo clears playData and resets UI state`() =
        runPlayerTest {
            coEvery { videoPlayRepository.getPlayData(any(), any(), any()) } coAnswers {
                CompletableDeferred<PlayData>().await()
                error("unreachable")
            }

            viewModel.playNewVideo(VideoListItem(aid = 10, cid = 20, title = "New Video"))

            val state = viewModel.uiState.value
            assertThat(state.aid).isEqualTo(10L)
            assertThat(state.cid).isEqualTo(20L)
            assertThat(state.title).isEqualTo("New Video")
            assertThat(state.isBuffering).isTrue()
            assertThat(state.availableQuality).isEmpty()
            assertThat(state.videoShot).isNull()
            assertThat(state.lastPlayed).isEqualTo(0)
        }

    @Test
    fun `playNewVideo emits videoSwitchEvent`() =
        runPlayerTest {
            coEvery { videoPlayRepository.getPlayData(any(), any(), any()) } coAnswers {
                CompletableDeferred<PlayData>().await()
                error("unreachable")
            }

            viewModel.videoSwitchEvent.test {
                viewModel.playNewVideo(VideoListItem(aid = 10, cid = 20, title = "New Video"))
                advanceUntilIdle()

                val event = awaitItem()
                assertThat(event.aid).isEqualTo(10L)
                assertThat(event.cid).isEqualTo(20L)
            }
        }

    @Test
    fun `playNewVideo pauses old player`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            coEvery { videoPlayRepository.getPlayData(any(), any(), any()) } coAnswers {
                CompletableDeferred<PlayData>().await()
                error("unreachable")
            }

            viewModel.playNewVideo(VideoListItem(aid = 10, cid = 20, title = "New"))

            verify { mockPlayer.pause() }
        }

    // ── deferred 详情协程陈旧性守卫（Task #31 Issue 3）──────

    @Test
    fun `playNewVideo with same aid but new cid discards stale deferred detail job`() =
        runPlayerTest {
            // cid==0 进入：详情协程挂起在加载中，详情返回的默认分P cid=111
            val detailFlow = MutableStateFlow<VideoDetail?>(null)
            every { videoInfoRepository.videoDetail } returns detailFlow
            val detail = fakeVideoDetail(cid = 111L)
            coEvery { videoInfoRepository.loadVideoDetail(any(), any(), any()) } coAnswers {
                delay(3_000L)
                detailFlow.value = detail
                detail
            }
            coEvery { videoPlayRepository.getPlayData(any(), any(), any()) } coAnswers {
                CompletableDeferred<PlayData>().await()
                error("unreachable")
            }

            viewModel.playNewVideo(VideoListItem(aid = 10L, cid = 0L, title = "P1"))
            runCurrent() // 启动 deferred 详情协程，停在 loadVideoDetail 挂起点

            // 同 aid 换分P：新请求带有效 cid=222，旧协程随后返回也必须作废
            viewModel.playNewVideo(VideoListItem(aid = 10L, cid = 222L, title = "P2"))
            advanceTimeBy(5_000L)
            runCurrent()

            // 旧协程不得以补齐的 111 覆盖新请求，也不得以 111 发起资源加载
            assertThat(viewModel.uiState.value.cid).isEqualTo(222L)
            coVerify(exactly = 0) {
                videoPlayRepository.getPlayData(aid = 10L, cid = 111L, preferApiType = any())
            }
            coVerify {
                videoPlayRepository.getPlayData(aid = 10L, cid = 222L, preferApiType = any())
            }

            viewModel.viewModelScope.cancel()
        }

    // ── cid!=0 详情协程陈旧性守卫（Task #33）──────────────────

    @Test
    fun `playNewVideo cid nonzero stale detail coroutine does not overwrite lastPlayed`() =
        runPlayerTest {
            // Given: 视频 A 的历史进度（cid=100 处断点 60s）
            val sharedFlow =
                MutableStateFlow(
                    VideoSharedState(aid = 10L, lastPlayedCid = 100L, lastPlayedTime = 60),
                )
            every { videoInfoRepository.videoSharedState } returns sharedFlow

            // loadVideoDetail(aid=10) 挂起直到测试手动释放
            val firstDetailGate = CompletableDeferred<Unit>()
            coEvery { videoInfoRepository.loadVideoDetail(aid = 10L, preferApiType = any(), bvid = any()) } coAnswers {
                firstDetailGate.await()
                null
            }
            coEvery { videoInfoRepository.loadVideoDetail(aid = 20L, preferApiType = any(), bvid = any()) } returns null

            // getPlayData 挂起不返回（本例不验证资源加载流程）
            coEvery { videoPlayRepository.getPlayData(any(), any(), any()) } coAnswers {
                CompletableDeferred<PlayData>().await()
                error("unreachable")
            }

            // When: 播放视频 A（aid=10, cid=100）—— 详情协程挂起在 loadVideoDetail
            viewModel.playNewVideo(VideoListItem(aid = 10L, cid = 100L, title = "Video A"))
            runCurrent() // 启动 detailJob，停在 loadVideoDetail 挂起点

            // 快速切换到视频 B（aid=20, cid=300）—— 递增 playRequestId + cancelPlaybackScopedJobs
            viewModel.playNewVideo(VideoListItem(aid = 20L, cid = 300L, title = "Video B"))
            runCurrent()

            // 释放旧详情协程的挂起点，协程恢复后 rid != playRequestId 守卫使其丢弃结果
            firstDetailGate.complete(Unit)
            advanceUntilIdle()

            // Assert: 旧协程不得以视频 A 的进度覆盖视频 B 的 lastPlayed
            assertThat(viewModel.uiState.value.lastPlayed).isEqualTo(0)
            assertThat(viewModel.uiState.value.aid).isEqualTo(20L)
            assertThat(viewModel.uiState.value.cid).isEqualTo(300L)

            viewModel.viewModelScope.cancel()
        }

    // ── 切集心跳取消（Task #31 Issue 4）──────────────────────

    @Test
    fun `playNewVideo cancels in-flight heartbeat of previous episode`() =
        runPlayerTest {
            every { Prefs.incognitoMode } returns false
            setVideoPlayer(mockPlayer)
            every { mockPlayer.currentPosition } returns 30_000L
            every { mockPlayer.duration } returns 120_000L
            coEvery { videoPlayRepository.getPlayData(any(), any(), any()) } coAnswers {
                CompletableDeferred<PlayData>().await()
            }
            coEvery { videoPlayRepository.getPlayData(any(), any(), any()) } coAnswers {
                CompletableDeferred<PlayData>().await()
                error("unreachable")
            }

            // 首次心跳上报挂起不返回（用于观察它是否被切集取消）；
            // 切集后的补报直接返回，避免遗留永不完成的协程任务
            val heartbeatStarted = CompletableDeferred<Unit>()
            val heartbeatCancelled = CompletableDeferred<Unit>()
            var heartbeatCalls = 0
            coEvery {
                videoPlayRepository.sendHeartbeat(any(), any(), any(), any(), any(), any(), any(), any())
            } coAnswers {
                heartbeatCalls++
                if (heartbeatCalls == 1) {
                    heartbeatStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (e: CancellationException) {
                        heartbeatCancelled.complete(Unit)
                        throw e
                    }
                }
            }

            // 不先 init，避免周期任务干扰：本例中 heartbeatJob 只能属于这一次上报
            viewModel.trySendHeartbeat()
            runCurrent()
            assertThat(heartbeatStarted.isCompleted).isTrue()

            // 切集：先取消上一集仍在飞行中的心跳任务
            viewModel.playNewVideo(VideoListItem(aid = 100L, cid = 201L, title = "Ep 2"))
            runCurrent()

            assertThat(heartbeatCancelled.isCompleted).isTrue()
            // 旧任务被取消，但切集补报仍正常发出（第 2 次调用）
            assertThat(heartbeatCalls).isEqualTo(2)

            viewModel.viewModelScope.cancel()
        }

    // ── online watching polling tests ────────────────────────

    /**
     * 初始化 ViewModel 并进入播放会话（会启动时钟与在线人数观察者任务）。
     */
    private fun initSession(
        aid: Long,
        cid: Long,
    ) {
        viewModel.init(
            aid = aid,
            cid = cid,
            epid = null,
            title = "Video",
            lastPlayed = 0,
            fromSeason = false,
            subType = 0,
            seasonId = 0,
            authorMid = 1L,
            authorName = "UP",
        )
    }

    @Test
    fun `init fetches online watching immediately when cid ready`() =
        runPlayerTest {
            coEvery { videoInfoRepository.getOnlineWatchingText(any(), any(), any()) } returns "9.4万+"

            initSession(aid = 10, cid = 20)
            runCurrent()

            assertThat(viewModel.uiState.value.onlineWatching).isEqualTo("9.4万+")
            viewModel.viewModelScope.cancel()
        }

    @Test
    fun `online watching refreshes periodically every 60s`() =
        runPlayerTest {
            var calls = 0
            coEvery { videoInfoRepository.getOnlineWatchingText(any(), any(), any()) } coAnswers {
                calls++
                "count$calls"
            }

            initSession(aid = 10, cid = 20)
            runCurrent()
            assertThat(viewModel.uiState.value.onlineWatching).isEqualTo("count1")

            advanceTimeBy(60_000L)
            runCurrent()
            assertThat(viewModel.uiState.value.onlineWatching).isEqualTo("count2")

            advanceTimeBy(60_000L)
            runCurrent()
            assertThat(viewModel.uiState.value.onlineWatching).isEqualTo("count3")
            viewModel.viewModelScope.cancel()
        }

    @Test
    fun `online watching keeps previous text on refresh failure`() =
        runPlayerTest {
            var calls = 0
            coEvery { videoInfoRepository.getOnlineWatchingText(any(), any(), any()) } coAnswers {
                calls++
                if (calls == 1) "9.4万+" else throw RuntimeException("network error")
            }

            initSession(aid = 10, cid = 20)
            runCurrent()
            assertThat(viewModel.uiState.value.onlineWatching).isEqualTo("9.4万+")

            advanceTimeBy(60_000L)
            runCurrent()
            assertThat(viewModel.uiState.value.onlineWatching).isEqualTo("9.4万+")
            viewModel.viewModelScope.cancel()
        }

    @Test
    fun `playNewVideo clears online watching then refetches for new cid instantly`() =
        runPlayerTest {
            coEvery { videoPlayRepository.getPlayData(any(), any(), any()) } coAnswers {
                CompletableDeferred<PlayData>().await()
                error("unreachable")
            }
            var calls = 0
            coEvery { videoInfoRepository.getOnlineWatchingText(any(), any(), any()) } coAnswers {
                calls++
                "count$calls"
            }

            initSession(aid = 10, cid = 20)
            runCurrent()
            assertThat(viewModel.uiState.value.onlineWatching).isEqualTo("count1")

            // 切集时同步清空旧文案；cid 变化触发观察者立即拉取，无需等待刷新周期
            viewModel.playNewVideo(VideoListItem(aid = 11, cid = 21, title = "Second"))
            assertThat(viewModel.uiState.value.onlineWatching).isEmpty()

            runCurrent()
            assertThat(viewModel.uiState.value.onlineWatching).isEqualTo("count2")

            // 验证第二次请求使用的是新视频的 aid/cid
            coVerify {
                videoInfoRepository.getOnlineWatchingText(aid = 11L, cid = 21L, preferApiType = any())
            }
            viewModel.viewModelScope.cancel()
        }

    @Test
    fun `online watching skips fetch while cid not ready and fetches once it becomes valid`() =
        runPlayerTest {
            var calls = 0
            coEvery { videoInfoRepository.getOnlineWatchingText(any(), any(), any()) } coAnswers {
                calls++
                "text$calls"
            }

            initSession(aid = 10, cid = 0)
            runCurrent()
            advanceTimeBy(6_000L)
            runCurrent()
            assertThat(calls).isEqualTo(0)

            // 详情返回、cid 就绪 → 立即拉取（无固定等待）
            updateUiState { it.copy(cid = 20L) }
            runCurrent()

            assertThat(calls).isEqualTo(1)
            assertThat(viewModel.uiState.value.onlineWatching).isEqualTo("text1")
            viewModel.viewModelScope.cancel()
        }

    @Test
    fun `online watching does not refetch when unrelated state changes`() =
        runPlayerTest {
            var calls = 0
            coEvery { videoInfoRepository.getOnlineWatchingText(any(), any(), any()) } coAnswers {
                calls++
                ""
            }

            initSession(aid = 10, cid = 20)
            runCurrent()
            assertThat(calls).isEqualTo(1)

            // 标题等无关字段变化不影响 cid 去重，不应重新拉取
            updateUiState { it.copy(title = "Changed") }
            runCurrent()
            assertThat(calls).isEqualTo(1)
            viewModel.viewModelScope.cancel()
        }

    // ── updatePlaySpeed tests ────────────────────────────────

    @Test
    fun `updatePlaySpeed updates state and player`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)

            viewModel.updatePlaySpeed(1.5f)

            assertThat(viewModel.uiState.value.playSpeed).isEqualTo(1.5f)
            verify { mockPlayer.speed = 1.5f }
        }

    @Test
    fun `updatePlaySpeed with forceUpdate applies even when unchanged`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)

            viewModel.updatePlaySpeed(1f, forceUpdate = true)

            assertThat(viewModel.uiState.value.playSpeed).isEqualTo(1f)
            verify { mockPlayer.speed = 1f }
        }

    @Test
    fun `updatePlaySpeed does nothing when speed unchanged and not forced`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)

            viewModel.updatePlaySpeed(1f)

            assertThat(viewModel.uiState.value.playSpeed).isEqualTo(1f)
            verify(exactly = 0) { mockPlayer.speed = any() }
        }

    // ── toggleLoop test ──────────────────────────────────────

    @Test
    fun `toggleLoop toggles isLooping`() =
        runPlayerTest {
            assertThat(viewModel.uiState.value.isLooping).isFalse()

            viewModel.toggleLoop()
            assertThat(viewModel.uiState.value.isLooping).isTrue()

            viewModel.toggleLoop()
            assertThat(viewModel.uiState.value.isLooping).isFalse()
        }

    // ── updateVideoAspectRatio test ──────────────────────────

    @Test
    fun `updateVideoAspectRatio updates state`() =
        runPlayerTest {
            viewModel.updateVideoAspectRatio(VideoAspectRatio.FourToThree)

            assertThat(viewModel.uiState.value.aspectRatio).isEqualTo(VideoAspectRatio.FourToThree)
        }

    @Test
    fun `cycleVideoAspectRatio cycles through aspect ratios and updates state`() =
        runPlayerTest {
            viewModel.updateVideoAspectRatio(VideoAspectRatio.Default)
            val next1 = viewModel.cycleVideoAspectRatio()
            assertThat(next1).isEqualTo(VideoAspectRatio.Crop)
            assertThat(viewModel.uiState.value.aspectRatio).isEqualTo(VideoAspectRatio.Crop)

            val next2 = viewModel.cycleVideoAspectRatio()
            assertThat(next2).isEqualTo(VideoAspectRatio.Stretch)
            assertThat(viewModel.uiState.value.aspectRatio).isEqualTo(VideoAspectRatio.Stretch)
        }

    // ── Listener callback tests ──────────────────────────────

    @Test
    fun `onError sets PlayerState Error and clears isBuffering`() =
        runPlayerTest {
            val listener = getVideoPlayerListener()
            updateUiState { it.copy(isBuffering = true) }

            listener.onError(RuntimeException("test error"))

            val state = viewModel.uiState.value
            assertThat(state.playerState).isInstanceOf(PlayerState.Error::class.java)
            assertThat((state.playerState as PlayerState.Error).message).isEqualTo("test error")
            assertThat(state.isBuffering).isFalse()
        }

    @Test
    fun `onError with null message uses default`() =
        runPlayerTest {
            val listener = getVideoPlayerListener()

            listener.onError(RuntimeException())

            val state = viewModel.uiState.value
            assertThat(state.playerState).isInstanceOf(PlayerState.Error::class.java)
            assertThat((state.playerState as PlayerState.Error).message).isEqualTo("Unknown error")
        }

    @Test
    fun `onPlay sets PlayerState Playing and clears isBuffering`() =
        runPlayerTest {
            val listener = getVideoPlayerListener()
            updateUiState { it.copy(isBuffering = true) }

            listener.onPlay()

            val state = viewModel.uiState.value
            assertThat(state.playerState).isEqualTo(PlayerState.Playing)
            assertThat(state.isBuffering).isFalse()
        }

    @Test
    fun `onPlay with lastPlayed greater than zero seeks and clears lastPlayed`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            val listener = getVideoPlayerListener()
            updateUiState { it.copy(lastPlayed = 30, isBuffering = true) }

            listener.onPlay()

            verify { mockPlayer.seekTo(30_000L) }
            assertThat(viewModel.uiState.value.lastPlayed).isEqualTo(0)
            assertThat(viewModel.uiState.value.showBackToStart).isTrue()
        }

    @Test
    fun `onPause sets PlayerState Paused`() =
        runPlayerTest {
            val listener = getVideoPlayerListener()

            listener.onPause()

            assertThat(viewModel.uiState.value.playerState).isEqualTo(PlayerState.Paused)
        }

    @Test
    fun `onBuffering sets isBuffering true`() =
        runPlayerTest {
            val listener = getVideoPlayerListener()

            listener.onBuffering()

            assertThat(viewModel.uiState.value.isBuffering).isTrue()
        }

    @Test
    fun `onEnd sets PlayerState Ended and emits PlayEnded effect`() =
        runPlayerTest {
            val listener = getVideoPlayerListener()

            viewModel.uiEffect.test {
                listener.onEnd()
                advanceUntilIdle()

                val effect = awaitItem()
                assertThat(effect).isEqualTo(PlayerUiEffect.PlayEnded)
            }

            assertThat(viewModel.uiState.value.playerState).isEqualTo(PlayerState.Ended)
        }

    // ── onPlaybackEnded tests ────────────────────────────────

    @Test
    fun `onPlaybackEnded with looping calls backToStart`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            updateUiState { it.copy(isLooping = true) }

            viewModel.onPlaybackEnded()

            verify { mockPlayer.seekTo(0) }
            assertThat(viewModel.uiState.value.showBackToStart).isFalse()
        }

    @Test
    fun `onPlaybackEnded without looping calls checkAndPlayNext`() =
        runPlayerTest {
            every { Prefs.actionAfterPlay } returns ActionAfterPlay.Pause
            updateUiState { it.copy(isLooping = false) }

            viewModel.onPlaybackEnded()
            advanceUntilIdle()

            assertThat(viewModel.uiState.value.showSkipToNextEp).isFalse()
        }

    // ── checkAndPlayNext tests ────────────────────────────────

    @Test
    fun `checkAndPlayNext with Pause action does nothing`() =
        runPlayerTest {
            every { Prefs.actionAfterPlay } returns ActionAfterPlay.Pause

            viewModel.checkAndPlayNext()
            advanceUntilIdle()

            assertThat(viewModel.uiState.value.showSkipToNextEp).isFalse()
        }

    @Test
    fun `checkAndPlayNext with Exit action emits FinishActivity`() =
        runPlayerTest {
            every { Prefs.actionAfterPlay } returns ActionAfterPlay.Exit

            viewModel.uiEffect.test {
                viewModel.checkAndPlayNext()
                advanceUntilIdle()

                val effect = awaitItem()
                assertThat(effect).isEqualTo(PlayerUiEffect.FinishActivity)
            }
        }

    @Test
    fun `checkAndPlayNext with PlayNext and no next target emits FinishActivity`() =
        runPlayerTest {
            every { Prefs.actionAfterPlay } returns ActionAfterPlay.PlayNext

            viewModel.uiEffect.test {
                viewModel.checkAndPlayNext()
                advanceUntilIdle()

                val effect = awaitItem()
                assertThat(effect).isEqualTo(PlayerUiEffect.FinishActivity)
            }
        }

    @Test
    fun `checkAndPlayNext with PlayRelated shows countdown`() =
        runPlayerTest {
            every { Prefs.actionAfterPlay } returns ActionAfterPlay.PlayRelated
            every { videoInfoRepository.relatedVideos } returns
                MutableStateFlow(
                    listOf(
                        RelatedVideo(
                            aid = 999L,
                            cid = 888L,
                            cover = "",
                            title = "Related Video",
                            duration = 0,
                            author = null,
                            jumpToSeason = false,
                            epid = null,
                            view = 0,
                            danmaku = 0,
                        ),
                    ),
                )

            viewModel.checkAndPlayNext()
            runCurrent()

            assertThat(viewModel.uiState.value.showSkipToNextEp).isTrue()
        }

    @Test
    fun `checkAndPlayNext with PlayRelated and no related videos falls through to PlayNext`() =
        runPlayerTest {
            every { Prefs.actionAfterPlay } returns ActionAfterPlay.PlayRelated
            every { videoInfoRepository.relatedVideos } returns MutableStateFlow(emptyList())

            viewModel.uiEffect.test {
                viewModel.checkAndPlayNext()
                advanceUntilIdle()

                val effect = awaitItem()
                assertThat(effect).isEqualTo(PlayerUiEffect.FinishActivity)
            }
        }

    @Test
    fun `checkAndPlayNext with multi-page video triggers countdown for next page`() =
        runPlayerTest {
            every { Prefs.actionAfterPlay } returns ActionAfterPlay.PlayNext
            updateUiState { it.copy(aid = 1L, cid = 100L) }
            val parentItem =
                dev.frost819.newbv.app.entity.player.VideoListItem(
                    aid = 1L,
                    cid = 100L,
                    title = "Video 1",
                    ugcPages =
                        listOf(
                            dev.frost819.newbv.biliapi.entity.video.VideoPage(
                                cid = 100L,
                                index = 1,
                                title = "P1",
                                duration = 100,
                                dimension =
                                    dev.frost819.newbv.biliapi.entity.video
                                        .Dimension(1920, 1080),
                            ),
                            dev.frost819.newbv.biliapi.entity.video.VideoPage(
                                cid = 101L,
                                index = 2,
                                title = "P2",
                                duration = 100,
                                dimension =
                                    dev.frost819.newbv.biliapi.entity.video
                                        .Dimension(1920, 1080),
                            ),
                        ),
                )
            every { videoInfoRepository.videoListFor(1L) } returns listOf(parentItem)

            viewModel.checkAndPlayNext()
            runCurrent()

            assertThat(viewModel.uiState.value.showSkipToNextEp).isTrue()
        }

    @Test
    fun `playNewVideo preserves current mediaProfile quality`() =
        runPlayerTest {
            updateUiState {
                it.copy(
                    mediaProfileState =
                        dev.frost819.newbv.app.ui.state.player.MediaProfileState(
                            qualityId = 120,
                            videoCodec = dev.frost819.newbv.data.datastore.VideoCodec.HEVC,
                            audio = dev.frost819.newbv.data.datastore.Audio.AHiRes,
                        ),
                )
            }

            viewModel.playNewVideo(
                dev.frost819.newbv.app.entity.player
                    .VideoListItem(aid = 1L, cid = 102L, title = "P2"),
            )

            assertThat(viewModel.uiState.value.mediaProfileState.qualityId).isEqualTo(120)
            assertThat(
                viewModel.uiState.value.mediaProfileState.videoCodec,
            ).isEqualTo(dev.frost819.newbv.data.datastore.VideoCodec.HEVC)
        }

    // ── cancelPlayNext test ───────────────────────────────────

    @Test
    fun `cancelPlayNext clears showSkipToNextEp and nextPlayInfo`() =
        runPlayerTest {
            updateUiState {
                it.copy(
                    showSkipToNextEp = true,
                    nextPlayInfo = NextPlayOverlayInfo(title = "test"),
                    nextPlayCountdownSec = 3,
                )
            }
            assertThat(viewModel.uiState.value.showSkipToNextEp).isTrue()
            assertThat(viewModel.uiState.value.nextPlayInfo).isNotNull()

            viewModel.cancelPlayNext()

            assertThat(viewModel.uiState.value.showSkipToNextEp).isFalse()
            assertThat(viewModel.uiState.value.nextPlayInfo).isNull()
            assertThat(viewModel.uiState.value.nextPlayCountdownSec).isEqualTo(0)
        }

    @Test
    fun `cancelled countdown does not overwrite uiState when cancelled`() =
        runPlayerTest {
            every { Prefs.actionAfterPlay } returns ActionAfterPlay.PlayRelated
            every { videoInfoRepository.relatedVideos } returns
                MutableStateFlow(
                    listOf(
                        RelatedVideo(
                            aid = 999L,
                            cid = 888L,
                            cover = "",
                            title = "Related Video",
                            duration = 0,
                            author = null,
                            jumpToSeason = false,
                            epid = null,
                            view = 0,
                            danmaku = 0,
                        ),
                    ),
                )

            viewModel.checkAndPlayNext()
            runCurrent()

            assertThat(viewModel.uiState.value.showSkipToNextEp).isTrue()
            assertThat(viewModel.uiState.value.nextPlayInfo).isNotNull()

            // 外部操作取消倒计时并更新 UI 状态
            viewModel.cancelPlayNext()

            // 外部操作设置了新的状态，确认被取消的协程 finally 不会将其覆写清空
            updateUiState {
                it.copy(
                    nextPlayInfo = NextPlayOverlayInfo(title = "Custom New Overlay"),
                )
            }

            advanceUntilIdle()

            // 验证 finally 块跳过了清理，没有覆写为 null
            val nextPlayInfo = viewModel.uiState.value.nextPlayInfo
            assertThat(nextPlayInfo?.title).isEqualTo("Custom New Overlay")
        }

    // ── updateMediaProfile tests ──────────────────────────────

    @Test
    fun `updateMediaProfile updates quality in state`() =
        runPlayerTest {
            viewModel.updateMediaProfile(MediaProfileSettingAction.SetQuality(116))

            assertThat(viewModel.uiState.value.mediaProfileState.qualityId).isEqualTo(116)
        }

    @Test
    fun `updateMediaProfile updates videoCodec in state`() =
        runPlayerTest {
            viewModel.updateMediaProfile(MediaProfileSettingAction.SetVideoCodec(VideoCodec.HEVC))

            assertThat(viewModel.uiState.value.mediaProfileState.videoCodec).isEqualTo(VideoCodec.HEVC)
        }

    @Test
    fun `updateMediaProfile updates audio in state`() =
        runPlayerTest {
            viewModel.updateMediaProfile(MediaProfileSettingAction.SetAudio(Audio.A132K))

            assertThat(viewModel.uiState.value.mediaProfileState.audio).isEqualTo(Audio.A132K)
        }

    @Test
    fun `updateMediaProfile does nothing when state unchanged`() =
        runPlayerTest {
            val before = viewModel.uiState.value.mediaProfileState

            viewModel.updateMediaProfile(MediaProfileSettingAction.SetQuality(80))

            assertThat(viewModel.uiState.value.mediaProfileState).isEqualTo(before)
        }

    @Test
    fun `updateMediaProfile with player pauses and re-resolves`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            every { mockPlayer.currentPosition } returns 5000L

            viewModel.updateMediaProfile(MediaProfileSettingAction.SetQuality(116))
            advanceUntilIdle()

            assertThat(viewModel.uiState.value.mediaProfileState.qualityId).isEqualTo(116)
            verify { mockPlayer.pause() }
        }

    // ── detachPlayer test ─────────────────────────────────────

    @Test
    fun `detachPlayer releases player and sets videoPlayer to null`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)

            viewModel.detachPlayer()

            verify { mockPlayer.release() }
            assertThat(viewModel.videoPlayer).isNull()
        }

    @Test
    fun `detachPlayer does nothing when player is null`() =
        runPlayerTest {
            viewModel.detachPlayer()

            assertThat(viewModel.videoPlayer).isNull()
        }

    @Test
    fun `detachPlayer triggers final heartbeat in applicationScope with timeout`() =
        runPlayerTest {
            every { Prefs.incognitoMode } returns false
            setVideoPlayer(mockPlayer)
            every { mockPlayer.currentPosition } returns 12_000L
            every { mockPlayer.duration } returns 60_000L
            viewModel.init(
                aid = 12345L,
                cid = 67890L,
                epid = null,
                title = "Test",
                lastPlayed = 0,
                fromSeason = false,
                subType = 0,
                seasonId = 0,
                authorName = "UP",
            )

            viewModel.detachPlayer()
            advanceUntilIdle()

            coVerify {
                videoPlayRepository.sendHeartbeat(
                    aid = 12345L,
                    cid = 67890L,
                    time = 12,
                    preferApiType = any(),
                )
            }
            assertThat(viewModel.hasInitializedSession).isFalse()
        }

    @Test
    fun `session initialization state toggles correctly`() =
        runPlayerTest {
            assertThat(viewModel.hasInitializedSession).isFalse()

            viewModel.init(
                aid = 100L,
                cid = 200L,
                epid = null,
                title = "Title",
                lastPlayed = 0,
                fromSeason = false,
                subType = 0,
                seasonId = 0,
                authorName = "UP",
            )

            assertThat(viewModel.hasInitializedSession).isTrue()

            viewModel.detachPlayer()

            assertThat(viewModel.hasInitializedSession).isFalse()

            // 收尾取消轮询任务，避免 runTest 泄漏检查因无限周期任务挂起
            viewModel.viewModelScope.cancel()
        }

    @Test
    fun `playNewVideo uploads previous episode progress in applicationScope without cancellation`() =
        runPlayerTest {
            every { Prefs.incognitoMode } returns false
            setVideoPlayer(mockPlayer)
            every { mockPlayer.currentPosition } returns 30_000L
            every { mockPlayer.duration } returns 120_000L
            coEvery { videoPlayRepository.getPlayData(any(), any(), any()) } coAnswers {
                CompletableDeferred<PlayData>().await()
            }

            viewModel.init(
                aid = 100L,
                cid = 200L,
                epid = null,
                title = "Ep 1",
                lastPlayed = 0,
                fromSeason = false,
                subType = 0,
                seasonId = 0,
                authorName = "UP",
            )

            viewModel.playNewVideo(
                VideoListItem(
                    aid = 100L,
                    cid = 201L,
                    title = "Ep 2",
                ),
            )
            viewModel.trySendHeartbeat()
            // 不能用 advanceUntilIdle：init 启动的在线人数观察者以 60s 周期
            // 无限轮询（viewModelScope 存活期间），虚拟时间将永无尽头。
            // 心跳上传协程无真实挂起点，runCurrent 即可将其恢复完成。
            runCurrent()

            coVerify {
                videoPlayRepository.sendHeartbeat(
                    aid = 100L,
                    cid = 200L,
                    time = 30,
                    preferApiType = any(),
                )
            }

            // 收尾取消轮询任务，避免 runTest 泄漏检查因无限周期任务挂起
            viewModel.viewModelScope.cancel()
        }

    // ── trySendHeartbeat test ─────────────────────────────────

    @Test
    fun `trySendHeartbeat does not update local history`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            every { mockPlayer.currentPosition } returns 5000L
            every { mockPlayer.duration } returns 60000L

            viewModel.trySendHeartbeat()

            verify(exactly = 0) { videoInfoRepository.updateHistory(any(), any()) }
        }

    // ── 解码回退 (#288) ───────────────────────────────────────

    private fun setPlayData(data: PlayData) {
        val field = PlayerViewModel::class.java.getDeclaredField("playData")
        field.isAccessible = true
        field.set(viewModel, data)
    }

    private fun setCdnCandidates(
        video: List<String>,
        audio: List<String>,
    ) {
        PlayerViewModel::class.java
            .getDeclaredField("videoCdnCandidates")
            .apply {
                isAccessible = true
                set(viewModel, video)
            }
        PlayerViewModel::class.java
            .getDeclaredField("audioCdnCandidates")
            .apply {
                isAccessible = true
                set(viewModel, audio)
            }
    }

    @Test
    fun `onError falls back to next CDN candidate when autoSelectCdn enabled`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            every { Prefs.autoSelectCdn } returns true
            every { mockPlayer.currentPosition } returns 5000L
            setCdnCandidates(
                video = listOf("https://cdn1.example/v.m4s", "https://cdn2.example/v.m4s"),
                audio = listOf("https://cdn1.example/a.m4s"),
            )

            getVideoPlayerListener().onError(RuntimeException("source error"))

            verify { mockPlayer.playUrl("https://cdn2.example/v.m4s", "https://cdn1.example/a.m4s") }
            verify { mockPlayer.prepare() }
            verify { mockPlayer.seekTo(5000L) }
            verify { mockPlayer.start() }
            assertThat(viewModel.uiState.value.playerState).isNotInstanceOf(PlayerState.Error::class.java)
        }

    @Test
    fun `onError sets error when no remaining CDN candidate`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            every { Prefs.autoSelectCdn } returns true
            setCdnCandidates(
                video = listOf("https://cdn1.example/v.m4s"),
                audio = emptyList(),
            )

            getVideoPlayerListener().onError(RuntimeException("boom"))

            assertThat(viewModel.uiState.value.playerState).isInstanceOf(PlayerState.Error::class.java)
        }

    @Test
    fun `onError sets error when autoSelectCdn disabled`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            every { Prefs.autoSelectCdn } returns false
            setCdnCandidates(
                video = listOf("https://cdn1.example/v.m4s", "https://cdn2.example/v.m4s"),
                audio = emptyList(),
            )

            getVideoPlayerListener().onError(RuntimeException("boom"))

            verify(exactly = 0) { mockPlayer.playUrl(any(), any()) }
            assertThat(viewModel.uiState.value.playerState).isInstanceOf(PlayerState.Error::class.java)
        }

    private fun dashVideo(
        quality: Int,
        codecId: Int,
        codecs: String,
        width: Int = 1920,
        height: Int = 1080,
    ) = DashVideo(
        quality = quality,
        baseUrl = "https://example.com/$quality-$codecId.m4s",
        bandwidth = 1_000_000,
        codecId = codecId,
        width = width,
        height = height,
        frameRate = "30",
        backUrl = emptyList(),
        codecs = codecs,
    )

    @Test
    fun `onVideoDecodeUnsupported falls back to next decodable codec and toasts`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            every { mockPlayer.currentPosition } returns 1000L
            setPlayData(
                PlayData(
                    dashVideos =
                        listOf(
                            dashVideo(120, 7, "avc1.640034", 2160, 3840),
                            dashVideo(120, 12, "hev1.1.6.L153.90", 2160, 3840),
                        ),
                    dashAudios = emptyList(),
                ),
            )
            updateUiState {
                it.copy(
                    mediaProfileState =
                        MediaProfileState(
                            qualityId = 120,
                            videoCodec = VideoCodec.AVC,
                            audio = Audio.A192K,
                        ),
                )
            }
            every { videoCapabilityProvider.isDecodable(match { it.codec == VideoCodec.AVC }) } returns false
            every { videoCapabilityProvider.isDecodable(match { it.codec == VideoCodec.HEVC }) } returns true

            viewModel.uiEffect.test {
                getVideoPlayerListener().onVideoDecodeUnsupported()
                advanceUntilIdle()

                val effect = awaitItem()
                assertThat(effect).isInstanceOf(PlayerUiEffect.ShowToast::class.java)
                assertThat((effect as PlayerUiEffect.ShowToast).message).contains("HEVC/H.265")
            }

            assertThat(viewModel.uiState.value.mediaProfileState.videoCodec).isEqualTo(VideoCodec.HEVC)
            assertThat(viewModel.uiState.value.mediaProfileState.qualityId).isEqualTo(120)
            verify { mockPlayer.playUrl(any(), any()) }
        }

    @Test
    fun `onVideoDecodeUnsupported falls back to untried combo even if capability rejects all`() =
        runPlayerTest {
            // 能力判定认为全部不可解，但仍有未尝试组合 → 应兜底尝试而非直接报错
            setVideoPlayer(mockPlayer)
            every { mockPlayer.currentPosition } returns 1000L
            setPlayData(
                PlayData(
                    dashVideos =
                        listOf(
                            dashVideo(120, 7, "avc1.640034", 2160, 3840),
                            dashVideo(80, 7, "avc1.640028"),
                        ),
                    dashAudios = emptyList(),
                ),
            )
            updateUiState {
                it.copy(
                    mediaProfileState =
                        MediaProfileState(qualityId = 120, videoCodec = VideoCodec.AVC, audio = Audio.A192K),
                )
            }
            every { videoCapabilityProvider.isDecodable(any()) } returns false

            viewModel.uiEffect.test {
                getVideoPlayerListener().onVideoDecodeUnsupported()
                advanceUntilIdle()
                awaitItem()
            }

            assertThat(viewModel.uiState.value.mediaProfileState.qualityId).isEqualTo(80)
            assertThat(viewModel.uiState.value.mediaProfileState.videoCodec).isEqualTo(VideoCodec.AVC)
            verify { mockPlayer.playUrl(any(), any()) }
        }

    @Test
    fun `init resets media profile from prefs`() {
        updateUiState {
            it.copy(
                mediaProfileState =
                    MediaProfileState(qualityId = 120, videoCodec = VideoCodec.HEVC, audio = Audio.ADolbyAtoms),
            )
        }

        viewModel.init(
            aid = 1L,
            cid = 2L,
            epid = null,
            title = "t",
            lastPlayed = 0,
            fromSeason = false,
            subType = 0,
            seasonId = 0,
            authorName = "",
        )

        val profile = viewModel.uiState.value.mediaProfileState
        assertThat(profile.qualityId).isEqualTo(Resolution.R1080P.code)
        assertThat(profile.videoCodec).isEqualTo(VideoCodec.AVC)
        assertThat(profile.audio).isEqualTo(Audio.A192K)
    }

    @Test
    fun `updateMediaProfile refreshes available codecs for new quality`() =
        runPlayerTest {
            setPlayData(
                PlayData(
                    dashVideos =
                        listOf(
                            dashVideo(116, 12, "hev1.1.6.L120.90"),
                            dashVideo(80, 7, "avc1.640028"),
                        ),
                    dashAudios = emptyList(),
                ),
            )

            viewModel.updateMediaProfile(MediaProfileSettingAction.SetQuality(116))

            assertThat(viewModel.uiState.value.availableVideoCodec).containsExactly(VideoCodec.HEVC)
        }

    @Test
    fun `updateMediaProfile resolves url by target codec`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            every { mockPlayer.currentPosition } returns 0L
            setPlayData(
                PlayData(
                    dashVideos =
                        listOf(
                            dashVideo(80, 7, "avc1.640028"),
                            dashVideo(80, 12, "hev1.1.6.L120.90"),
                        ),
                    dashAudios = emptyList(),
                ),
            )
            updateUiState {
                it.copy(
                    mediaProfileState =
                        MediaProfileState(qualityId = 80, videoCodec = VideoCodec.AVC, audio = Audio.A192K),
                )
            }

            viewModel.updateMediaProfile(MediaProfileSettingAction.SetVideoCodec(VideoCodec.HEVC))
            advanceUntilIdle()

            // baseUrl 形如 https://example.com/<quality>-<codecId>.m4s
            verify { mockPlayer.playUrl(match { it.contains("80-12") }, any()) }
        }

    @Test
    fun `onVideoDecodeUnsupported fails when no candidate left`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            every { mockPlayer.currentPosition } returns 1000L
            setPlayData(
                PlayData(
                    dashVideos = listOf(dashVideo(120, 7, "avc1.640034", 2160, 3840)),
                    dashAudios = emptyList(),
                ),
            )
            updateUiState {
                it.copy(
                    mediaProfileState =
                        MediaProfileState(qualityId = 120, videoCodec = VideoCodec.AVC, audio = Audio.A192K),
                )
            }
            every { videoCapabilityProvider.isDecodable(any()) } returns false

            getVideoPlayerListener().onVideoDecodeUnsupported()
            advanceUntilIdle()

            assertThat(viewModel.uiState.value.playerState).isInstanceOf(PlayerState.Error::class.java)
        }

    // ── loadVideoDetail cid tests ────────────────────────────

    private fun fakeVideoDetail(cid: Long): VideoDetail {
        val detail = mockk<VideoDetail>(relaxed = true)
        every { detail.aid } returns 10L
        every { detail.cid } returns cid
        every { detail.author } returns Author(mid = 42L, name = "UP", face = "face")
        return detail
    }

    @Test
    fun `loadVideoDetail preserves clicked part cid`() =
        runPlayerTest {
            // 回归：点击指定分P进入播放器时，详情接口返回的默认分P cid（第一个分P）
            // 不得覆盖传入的 cid，否则播放的不是所选分P
            val detail = fakeVideoDetail(cid = 111L)
            coEvery { videoInfoRepository.loadVideoDetail(any(), any(), any()) } returns detail
            updateUiState { it.copy(aid = 10, cid = 333L) }

            viewModel.loadVideoDetail(aid = 10)
            runCurrent()

            val state = viewModel.uiState.value
            assertThat(state.cid).isEqualTo(333L)
            assertThat(state.authorMid).isEqualTo(42L)
        }

    @Test
    fun `loadVideoDetail fills default cid when entry cid is zero`() =
        runPlayerTest {
            // 直进播放器（route.cid = 0）时用详情返回的默认分P补齐
            val detail = fakeVideoDetail(cid = 111L)
            coEvery { videoInfoRepository.loadVideoDetail(any(), any(), any()) } returns detail
            updateUiState { it.copy(aid = 10, cid = 0L) }

            viewModel.loadVideoDetail(aid = 10)
            runCurrent()

            assertThat(viewModel.uiState.value.cid).isEqualTo(111L)
        }

    // ── Network Fault Tolerance & Retry tests ────────────────

    @Test
    fun `canDowngradeQuality returns true when lower qualities are available`() {
        updateUiState {
            it.copy(
                mediaProfileState = MediaProfileState(qualityId = 80),
                availableQuality = mapOf(112 to "1080P+", 80 to "1080P", 64 to "720P", 32 to "480P"),
            )
        }

        assertThat(viewModel.canDowngradeQuality()).isTrue()
    }

    @Test
    fun `canDowngradeQuality returns false when currently at lowest quality`() {
        updateUiState {
            it.copy(
                mediaProfileState = MediaProfileState(qualityId = 32),
                availableQuality = mapOf(112 to "1080P+", 80 to "1080P", 64 to "720P", 32 to "480P"),
            )
        }

        assertThat(viewModel.canDowngradeQuality()).isFalse()
    }

    @Test
    fun `retryPlayback downgrades to next lower quality when requested`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            every { mockPlayer.currentPosition } returns 45000L
            coEvery { videoPlayRepository.getPlayData(any(), any(), any()) } coAnswers {
                CompletableDeferred<PlayData>().await()
                error("unreachable")
            }

            updateUiState {
                it.copy(
                    aid = 100L,
                    cid = 200L,
                    mediaProfileState = MediaProfileState(qualityId = 80),
                    availableQuality = mapOf(80 to "1080P", 64 to "720P", 32 to "480P"),
                    playerState = PlayerState.Error(message = "Network error"),
                )
            }

            viewModel.retryPlayback(downgradeQuality = true)
            runCurrent()

            // FIX-11 起 retryPlayback 不再同步更新 lastPlayed，
            // 续播位置改由 resolveUrlsAndPlay 成功后显式 seekTo(currentMs) 恢复，
            // 避免与历史进度恢复逻辑（hasSeekToHistoryPosition）产生冲突
            assertThat(viewModel.uiState.value.mediaProfileState.qualityId).isEqualTo(64)
        }

    @Test
    fun `buffering watchdog transitions to Error after timeout`() =
        runPlayerTest {
            every { Prefs.autoSelectCdn } returns false
            val listener = getVideoPlayerListener()

            updateUiState {
                it.copy(
                    playerState = PlayerState.Playing,
                    isBuffering = false,
                )
            }

            listener.onBuffering()
            runCurrent()
            assertThat(viewModel.uiState.value.isBuffering).isTrue()

            advanceTimeBy(18001)
            runCurrent()

            val state = viewModel.uiState.value.playerState
            assertThat(state).isInstanceOf(PlayerState.Error::class.java)
            val errorState = state as PlayerState.Error
            assertThat(errorState.type).isEqualTo(PlayerErrorType.Timeout)
        }

    @Test
    fun `buffering watchdog cancels when playback starts`() =
        runPlayerTest {
            every { Prefs.autoSelectCdn } returns false
            val listener = getVideoPlayerListener()

            updateUiState {
                it.copy(
                    playerState = PlayerState.Playing,
                    isBuffering = false,
                )
            }

            listener.onBuffering()
            runCurrent()
            assertThat(viewModel.uiState.value.isBuffering).isTrue()

            advanceTimeBy(5000)
            listener.onPlay()
            runCurrent()
            assertThat(viewModel.uiState.value.isBuffering).isFalse()

            advanceTimeBy(20000)
            runCurrent()

            assertThat(viewModel.uiState.value.playerState).isEqualTo(PlayerState.Playing)
        }

    @Test
    fun `buffering watchdog does not trigger error when state is Ended`() =
        runPlayerTest {
            every { Prefs.autoSelectCdn } returns false
            val listener = getVideoPlayerListener()

            updateUiState {
                it.copy(
                    playerState = PlayerState.Playing,
                    isBuffering = false,
                )
            }

            listener.onBuffering()
            runCurrent()
            assertThat(viewModel.uiState.value.isBuffering).isTrue()

            updateUiState { it.copy(playerState = PlayerState.Ended) }

            advanceTimeBy(18001)
            runCurrent()

            assertThat(viewModel.uiState.value.playerState).isEqualTo(PlayerState.Ended)
        }

    @Test
    fun `buffering watchdog dismisses and does not trigger error when player is actually playing`() =
        runPlayerTest {
            every { Prefs.autoSelectCdn } returns false
            val listener = getVideoPlayerListener()
            setVideoPlayer(mockPlayer)
            every { mockPlayer.isPlaying } returns true

            updateUiState {
                it.copy(
                    playerState = PlayerState.Playing,
                    isBuffering = false,
                )
            }

            listener.onBuffering()
            runCurrent()

            advanceTimeBy(18001)
            runCurrent()

            assertThat(viewModel.uiState.value.playerState).isEqualTo(PlayerState.Playing)
            assertThat(viewModel.uiState.value.isBuffering).isFalse()
        }

    @Test
    fun `retryPlayback transitions to Error state when play url resolution throws exception`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)
            every { mockPlayer.currentPosition } returns 30000L
            coEvery { videoPlayRepository.getPlayData(any(), any(), any()) } throws
                RuntimeException("CDN resolution failed")

            updateUiState {
                it.copy(
                    aid = 100L,
                    cid = 200L,
                    mediaProfileState = MediaProfileState(qualityId = 80),
                    availableQuality = mapOf(80 to "1080P", 64 to "720P"),
                    playerState = PlayerState.Error(message = "Previous error"),
                )
            }

            viewModel.retryPlayback(downgradeQuality = true)
            runCurrent()

            val state = viewModel.uiState.value.playerState
            assertThat(state).isInstanceOf(PlayerState.Error::class.java)
            val error = state as PlayerState.Error
            assertThat(error.message).contains("CDN resolution failed")
            assertThat(viewModel.uiState.value.isBuffering).isFalse()
        }

    // ── loadVideoJob 取消与 requestId 守卫回归（Task #40）─────────────────

    /**
     * Issue1 回归：切到 cid==0 的视频时，cancelPlaybackScopedJobs 必须取消上一个视频的 loadVideoJob。
     *
     * 场景：视频 A（cid=100）正在 resolveUrlsAndPlay 挂起等待网络响应，此时用户切到
     * 视频 B（cid=0）。旧版本 cancelPlaybackScopedJobs 未取消 loadVideoJob，导致视频 A
     * 的协程完成后以陈旧结果调用 executePlayback，实际播放了视频 A。
     * 修复后：loadVideoJob?.cancel() 加入 cancelPlaybackScopedJobs，同时 loadVideoWithResources
     * 中的 requestId 快照守卫作为第二道保险，确保陈旧结果被丢弃。
     */
    @Test
    fun `playNewVideo to cid-zero cancels in-flight loadVideoJob of previous video`() =
        runPlayerTest {
            setVideoPlayer(mockPlayer)

            // 视频 A：getPlayData 挂起不返回，模拟网络延迟
            // 修复前 loadVideoJob 未被取消，协程完成后会调用 executePlayback
            coEvery { videoPlayRepository.getPlayData(aid = 10L, cid = 100L, preferApiType = any()) } coAnswers {
                awaitCancellation()
            }
            // 视频 B：cid==0 走 deferredDetailJob，详情加载也挂起（本例不关心 B 的加载完成）
            coEvery { videoInfoRepository.loadVideoDetail(aid = 20L, preferApiType = any(), bvid = any()) } coAnswers {
                awaitCancellation()
            }

            // Step 1: 播放视频 A（cid=100）—— loadVideoJob 启动，停在 awaitCancellation
            viewModel.playNewVideo(VideoListItem(aid = 10L, cid = 100L, title = "Video A"))
            runCurrent() // 将 loadVideoJob 推进到挂起点

            // Step 2: 切到视频 B（cid=0）—— playRequestId 递增，cancelPlaybackScopedJobs 取消 loadVideoJob
            viewModel.playNewVideo(VideoListItem(aid = 20L, cid = 0L, title = "Video B"))
            runCurrent() // 处理取消信号

            advanceUntilIdle()

            // Assert: 视频 A 的 executePlayback 从未被调用，即 playUrl/prepare/start 均未被调用
            verify(exactly = 0) { mockPlayer.playUrl(any(), any()) }
            verify(exactly = 0) { mockPlayer.prepare() }
            verify(exactly = 0) { mockPlayer.start() }

            viewModel.viewModelScope.cancel()
        }
}
