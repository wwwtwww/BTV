package dev.frost819.newbv.app.viewmodel.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.frost819.newbv.app.data.AccountRepositoryImpl
import dev.frost819.newbv.app.ui.component.home.HeroShowcaseData
import dev.frost819.newbv.app.ui.component.videocard.VideoCardData
import dev.frost819.newbv.biliapi.entity.home.RecommendData
import dev.frost819.newbv.biliapi.entity.home.RecommendPage
import dev.frost819.newbv.biliapi.entity.home.VideoBriefMeta
import dev.frost819.newbv.biliapi.entity.rank.PopularVideoData
import dev.frost819.newbv.biliapi.entity.rank.PopularVideoPage
import dev.frost819.newbv.biliapi.entity.ugc.UgcItem
import dev.frost819.newbv.biliapi.entity.user.DynamicVideo
import dev.frost819.newbv.biliapi.entity.user.DynamicVideoData
import dev.frost819.newbv.biliapi.repositories.RecommendVideoRepository
import dev.frost819.newbv.biliapi.repositories.UserRepository
import dev.frost819.newbv.biliapi.util.runSuspendCatching
import dev.frost819.newbv.core.log.Loggers
import dev.frost819.newbv.data.datastore.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import javax.inject.Inject
import dev.frost819.newbv.biliapi.entity.ApiType as BiliApiType
import dev.frost819.newbv.data.datastore.ApiType as DataApiType

/** 网络请求超时时间（毫秒）。 */
private const val LOAD_TIMEOUT_MS = 10_000L

/** Hero 看板卡片获焦防抖时长（毫秒），避免遥控器快速游走造成背景闪烁。 */
const val HERO_FOCUS_DEBOUNCE_MS = 400L

/** Hero 补充元数据单次请求超时时间（毫秒）。 */
private const val HERO_META_TIMEOUT_MS = 5_000L

/** Hero 补充元数据内存 LRU 缓存容量上限。 */
private const val HERO_META_CACHE_MAX_SIZE = 48

/** 默认推荐泳道标题。 */
private const val SHELF_TITLE_RECOMMEND = "为你推荐"

/** 默认热门泳道标题。 */
private const val SHELF_TITLE_POPULAR = "今日热门"

/** 默认关注动态泳道标题。 */
private const val SHELF_TITLE_DYNAMICS = "关注动态"

/**
 * 首页 Tab 状态。
 *
 * @property heroShowcase 顶部 Hero Showcase 当前展示的数据（综合「精选」视图使用）。
 */
data class HomeUiState(
    val recommendItems: List<UgcItem> = emptyList(),
    val recommendLoading: Boolean = false,
    val recommendRefreshing: Boolean = false,
    val recommendRefreshVersion: Int = 0,
    val recommendHasMore: Boolean = true,
    val recommendError: Boolean = false,
    val popularItems: List<UgcItem> = emptyList(),
    val popularLoading: Boolean = false,
    val popularRefreshing: Boolean = false,
    val popularRefreshVersion: Int = 0,
    val popularHasMore: Boolean = true,
    val popularError: Boolean = false,
    val dynamicItems: List<DynamicVideo> = emptyList(),
    val dynamicLoading: Boolean = false,
    val dynamicRefreshing: Boolean = false,
    val dynamicRefreshVersion: Int = 0,
    val dynamicHasMore: Boolean = true,
    val dynamicError: Boolean = false,
    val isLogin: Boolean = false,
    val currentUid: Long = 0L,
    val heroShowcase: HeroShowcaseData? = null,
)

/**
 * 首页 ViewModel。
 *
 * 管理推荐、热门、动态三个 Tab 的数据加载、分页、刷新，以及综合页顶部 Hero Showcase
 * 的 400ms 获焦防抖切换与按需轻量元数据补全（LRU 缓存）。
 * 使用 [StateFlow] 暴露状态，UI 通过 [uiState] 观察。
 *
 * @property recommendVideoRepository 推荐/热门数据仓库。
 * @property userRepository 动态数据仓库。
 * @property accountRepository 账户仓库（监听登录状态变化）。
 */
@HiltViewModel
class HomeViewModel
    @Inject
    constructor(
        private val recommendVideoRepository: RecommendVideoRepository,
        private val userRepository: UserRepository,
        private val accountRepository: AccountRepositoryImpl,
    ) : ViewModel() {
        private val logger = Loggers.get("HomeViewModel")

        /** 将 data 层 ApiType 映射为 bili-api 层 ApiType。 */
        private fun prefApiType(): BiliApiType =
            when (Prefs.apiType) {
                DataApiType.Web -> BiliApiType.Web
                DataApiType.App -> BiliApiType.App
            }

        private val _uiState = MutableStateFlow(HomeUiState())
        val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

        private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)

        /** 首页一次性 Toast 提示事件流（如刷新失败、暂无更多内容）。 */
        val toastEvents: SharedFlow<String> = _toastEvents.asSharedFlow()

        private var recommendNextPage = RecommendPage()
        private var popularNextPage = PopularVideoPage()
        private var dynamicCurrentPage = 0
        private var dynamicHistoryOffset: String? = null
        private var dynamicUpdateBaseline: String? = null

        private var recommendLoadJob: Job? = null
        private var popularLoadJob: Job? = null
        private var dynamicLoadJob: Job? = null
        private var heroDebounceJob: Job? = null
        private var recommendRequestId = 0
        private var popularRequestId = 0
        private var dynamicRequestId = 0

        /**
         * 视频轻量简介/分区内存 LRU 缓存，避免遥控器来回浏览时重复请求详情接口。
         *
         * 注意：[LinkedHashMap] 非线程安全，设计为仅在主线程（[Dispatchers.Main]）进行读写访问。
         */
        private val heroMetaCache =
            object : LinkedHashMap<Long, VideoBriefMeta>(HERO_META_CACHE_MAX_SIZE, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, VideoBriefMeta>?): Boolean =
                    size > HERO_META_CACHE_MAX_SIZE
            }

        init {
            _uiState.update { it.copy(isLogin = Prefs.isLogin) }
            loadRecommend()
            loadPopular()
            if (Prefs.isLogin) loadDynamic()

            viewModelScope.launch {
                accountRepository.uiState
                    .map { it.uid to it.isLogin }
                    .distinctUntilChanged()
                    .collect { (uid, isLogin) ->
                        if (isLogin != _uiState.value.isLogin) {
                            updateLoginState(isLogin)
                        } else if (isLogin && uid != 0L && uid != _uiState.value.currentUid) {
                            onUserSwitched(uid)
                        }
                    }
            }
        }

        /**
         * 当综合页下方横向泳道卡片获得焦点时触发 Hero 看板预备切换。
         *
         * 严格执行 [HERO_FOCUS_DEBOUNCE_MS]（400ms）防抖：
         * - 若用户在 400ms 内继续按方向键移动焦点，前一次挂起任务立即取消，不触发任何 UI 重绘或网络请求；
         * - 焦点稳定停留满 400ms 后更新 [HomeUiState.heroShowcase]，并在非降级模式下按需补全缺失的分区与简介。
         *
         * @param card 当前获焦的视频卡片数据。
         * @param shelfTitle 卡片所属泳道标题（如「为你推荐」「关注动态」「今日热门」）。
         * @param allowNetworkEnrich 是否允许在缺失分区或简介时发起轻量网络补全（静态省流降级模式下传 false）。
         */
        fun onHeroCandidateFocused(
            card: VideoCardData,
            shelfTitle: String = "",
            allowNetworkEnrich: Boolean = true,
        ) {
            val cachedMeta = heroMetaCache[card.avid]
            val candidate =
                HeroShowcaseData
                    .fromVideoCardData(card, shelfTitle)
                    .let { base -> if (cachedMeta != null) base.mergeBriefMeta(cachedMeta) else base }

            val currentHero = _uiState.value.heroShowcase
            val isSameTarget =
                currentHero != null &&
                    currentHero.avid == candidate.avid &&
                    currentHero.sourceShelfTitle == candidate.sourceShelfTitle
            if (isSameTarget && !needsBriefMetaEnrichment(currentHero, allowNetworkEnrich)) {
                return
            }

            heroDebounceJob?.cancel()
            heroDebounceJob =
                viewModelScope.launch {
                    delay(HERO_FOCUS_DEBOUNCE_MS)
                    _uiState.update { it.copy(heroShowcase = candidate) }

                    if (needsBriefMetaEnrichment(candidate, allowNetworkEnrich)) {
                        enrichHeroShowcaseMeta(aid = card.avid, bvid = card.bvid)
                    }
                }
        }

        private fun needsBriefMetaEnrichment(
            showcase: HeroShowcaseData?,
            allowNetworkEnrich: Boolean,
        ): Boolean {
            if (showcase == null || !allowNetworkEnrich) return false
            if (showcase.isPgc || showcase.avid <= 0L) return false
            if (heroMetaCache.containsKey(showcase.avid)) return false
            return showcase.tagName.isNullOrBlank() || showcase.description.isNullOrBlank()
        }

        private suspend fun enrichHeroShowcaseMeta(
            aid: Long,
            bvid: String,
        ) {
            val fetched =
                runSuspendCatching {
                    withTimeout(HERO_META_TIMEOUT_MS) {
                        recommendVideoRepository.getVideoBriefMeta(aid = aid, bvid = bvid)
                    }
                }.getOrElse { error ->
                    logger.debug { "Hero brief meta fetch skipped for aid=$aid: ${error.message}" }
                    null
                } ?: return

            withContext(Dispatchers.Main.immediate) {
                heroMetaCache[aid] = fetched
                _uiState.update { state ->
                    val active = state.heroShowcase
                    if (active != null && active.avid == aid) {
                        state.copy(heroShowcase = active.mergeBriefMeta(fetched))
                    } else {
                        state
                    }
                }
            }
        }

        private fun buildSeedHeroFromUgc(
            item: UgcItem,
            shelfTitle: String,
        ): HeroShowcaseData {
            val base = HeroShowcaseData.fromUgcItem(item, shelfTitle)
            val cached = heroMetaCache[item.aid]
            return if (cached != null) base.mergeBriefMeta(cached) else base
        }

        private fun buildSeedHeroFromDynamic(
            item: DynamicVideo,
            shelfTitle: String,
        ): HeroShowcaseData {
            val card = VideoCardData.fromDynamicVideo(item)
            val base = HeroShowcaseData.fromVideoCardData(card, shelfTitle)
            val cached = heroMetaCache[item.aid]
            return if (cached != null) base.mergeBriefMeta(cached) else base
        }

        /**
         * 加载推荐视频。
         *
         * 列表为空时视为首次加载，连续请求直到 >= 24 条或达到 3 次上限；
         * 列表非空时视为加载更多，只请求一页。
         *
         * 每页请求使用独立的 [LOAD_TIMEOUT_MS] 超时：首次补齐首屏时某一页超时
         * 不应导致已加载的数据被标记为失败（避免"部分列表 + 报错"）。仅当列表
         * 最终为空时才置 [HomeUiState.recommendError]。
         */
        fun loadRecommend() {
            val current = _uiState.value
            if (current.recommendLoading || !current.recommendHasMore) {
                logger.debug {
                    "loadRecommend skipped: loading=${current.recommendLoading}, hasMore=${current.recommendHasMore}"
                }
                return
            }

            _uiState.update { it.copy(recommendLoading = true, recommendError = false) }
            val requestId = ++recommendRequestId

            recommendLoadJob =
                viewModelScope.launch {
                    // 首次加载（列表为空）需要连续请求补齐首屏；已有数据时每次只追加一页，
                    val isFirstLoad = _uiState.value.recommendItems.isEmpty()
                    val maxLoadCount = if (isFirstLoad) 3 else 1
                    var loadCount = 0
                    var failed = false
                    try {
                        while (loadCount < maxLoadCount && isActive) {
                            var fetchedData: RecommendData? = null
                            runSuspendCatching {
                                withTimeout(LOAD_TIMEOUT_MS) {
                                    recommendVideoRepository.getRecommendVideos(
                                        page = recommendNextPage,
                                        preferApiType = prefApiType(),
                                    )
                                }
                            }.onSuccess { data ->
                                fetchedData = data
                            }.onFailure { error ->
                                logger.error(error) { "Failed to load recommend videos" }
                                failed = true
                            }

                            val data = fetchedData ?: break

                            if (data.items.isEmpty()) {
                                logger.debug {
                                    "loadRecommend received transient empty items on page $recommendNextPage, " +
                                        "cursor preserved for retry"
                                }
                                if (!data.hasMore) {
                                    _uiState.update { it.copy(recommendHasMore = false) }
                                }
                                // 遇到偶发空页时不推进游标，保持游标以便下次重试同一页（避免永久跳页丢失数据）
                                break
                            }

                            // 仅在成功获取非空数据后推进游标
                            recommendNextPage = data.nextPage
                            _uiState.update { state ->
                                val seededHero =
                                    state.heroShowcase
                                        ?: buildSeedHeroFromUgc(data.items.first(), SHELF_TITLE_RECOMMEND)
                                state.copy(
                                    recommendItems = state.recommendItems + data.items,
                                    recommendHasMore = data.hasMore,
                                    heroShowcase = seededHero,
                                )
                            }
                            loadCount++
                            if (!data.hasMore || !isFirstLoad || _uiState.value.recommendItems.size >= 24) break
                        }

                        // 首屏补齐失败时，只要已拿到部分数据就静默停止（避免"部分列表 + 报错"）；
                        // 加载更多失败则照常报错，让底部提示可重试
                        val hasItems = _uiState.value.recommendItems.isNotEmpty()
                        val showError = failed && (!hasItems || !isFirstLoad)
                        if (showError) {
                            _uiState.update { it.copy(recommendError = true) }
                        }
                    } finally {
                        if (recommendRequestId == requestId) {
                            _uiState.update { it.copy(recommendLoading = false) }
                        }
                    }
                }
        }

        /**
         * 刷新推荐视频（向后翻页获取新批次，不重置游标）。
         *
         * 刷新期间保留旧列表避免界面闪烁；到达末尾或返回空页时自动回绕到第 1 页；
         * 请求失败时保留旧列表并发送 Toast 提示（列表为空时置 [HomeUiState.recommendError]）。
         */
        fun refreshRecommend() {
            recommendLoadJob?.cancel()
            heroDebounceJob?.cancel()

            val startPage =
                if (_uiState.value.recommendHasMore) {
                    recommendNextPage
                } else {
                    RecommendPage()
                }
            val hadItems = _uiState.value.recommendItems.isNotEmpty()
            _uiState.update {
                it.copy(
                    recommendLoading = true,
                    recommendRefreshing = true,
                    recommendError = false,
                )
            }
            val requestId = ++recommendRequestId

            recommendLoadJob =
                viewModelScope.launch {
                    try {
                        var failed = false
                        var data: RecommendData? = null

                        runSuspendCatching {
                            withTimeout(LOAD_TIMEOUT_MS) {
                                recommendVideoRepository.getRecommendVideos(
                                    page = startPage,
                                    preferApiType = prefApiType(),
                                )
                            }
                        }.onSuccess { result ->
                            data = result
                        }.onFailure { error ->
                            logger.error(error) { "Failed to refresh recommend videos" }
                            failed = true
                        }

                        if (!failed && data?.items.isNullOrEmpty() && startPage != RecommendPage()) {
                            logger.debug { "refreshRecommend hit empty page $startPage, wrapping around to page 1" }
                            runSuspendCatching {
                                withTimeout(LOAD_TIMEOUT_MS) {
                                    recommendVideoRepository.getRecommendVideos(
                                        page = RecommendPage(),
                                        preferApiType = prefApiType(),
                                    )
                                }
                            }.onSuccess { wrapped ->
                                data = wrapped
                            }.onFailure { error ->
                                logger.error(error) { "Failed to wrap-around refresh recommend videos" }
                                failed = true
                            }
                        }

                        val fetched = data
                        if (failed) {
                            if (hadItems) {
                                _toastEvents.tryEmit("推荐刷新失败，请稍后重试")
                            } else {
                                _uiState.update { it.copy(recommendError = true) }
                            }
                        } else if (fetched != null && fetched.items.isNotEmpty()) {
                            recommendNextPage = fetched.nextPage
                            _uiState.update { state ->
                                val nextHero =
                                    if (state.heroShowcase == null ||
                                        state.heroShowcase.sourceShelfTitle == SHELF_TITLE_RECOMMEND
                                    ) {
                                        buildSeedHeroFromUgc(fetched.items.first(), SHELF_TITLE_RECOMMEND)
                                    } else {
                                        state.heroShowcase
                                    }
                                state.copy(
                                    recommendItems = fetched.items,
                                    recommendHasMore = fetched.hasMore,
                                    recommendRefreshVersion = state.recommendRefreshVersion + 1,
                                    heroShowcase = nextHero,
                                )
                            }
                        } else if (fetched != null) {
                            _uiState.update { it.copy(recommendHasMore = fetched.hasMore) }
                            if (hadItems) {
                                _toastEvents.tryEmit("暂无更多推荐内容")
                            }
                        }
                    } finally {
                        if (recommendRequestId == requestId) {
                            _uiState.update {
                                it.copy(
                                    recommendLoading = false,
                                    recommendRefreshing = false,
                                )
                            }
                        }
                    }
                }
        }

        /**
         * 加载更多热门视频。
         *
         * 超过 [LOAD_TIMEOUT_MS] 未返回时标记为加载失败。
         */
        fun loadPopular() {
            val current = _uiState.value
            if (current.popularLoading || !current.popularHasMore) {
                logger.debug {
                    "loadPopular skipped: loading=${current.popularLoading}, hasMore=${current.popularHasMore}"
                }
                return
            }

            _uiState.update { it.copy(popularLoading = true, popularError = false) }
            val requestId = ++popularRequestId

            popularLoadJob =
                viewModelScope.launch {
                    try {
                        runSuspendCatching {
                            withTimeout(LOAD_TIMEOUT_MS) {
                                val data =
                                    recommendVideoRepository.getPopularVideos(
                                        page = popularNextPage,
                                        preferApiType = prefApiType(),
                                    )
                                popularNextPage = data.nextPage
                                _uiState.update { state ->
                                    val fallbackHero =
                                        state.heroShowcase
                                            ?: data.list.firstOrNull()?.let {
                                                buildSeedHeroFromUgc(it, SHELF_TITLE_POPULAR)
                                            }
                                    state.copy(
                                        popularItems = state.popularItems + data.list,
                                        popularHasMore = !data.noMore,
                                        heroShowcase = fallbackHero,
                                    )
                                }
                            }
                        }.onFailure { error ->
                            logger.error(error) { "Failed to load popular videos" }
                            _uiState.update { it.copy(popularError = true) }
                        }
                    } finally {
                        if (popularRequestId == requestId) {
                            _uiState.update { it.copy(popularLoading = false) }
                        }
                    }
                }
        }

        /**
         * 刷新热门视频（向后翻页获取新批次，不重置游标）。
         *
         * 刷新期间保留旧列表避免界面闪烁；到达末尾或返回空页时自动回绕到第 1 页；
         * 请求失败时保留旧列表并发送 Toast 提示（列表为空时置 [HomeUiState.popularError]）。
         */
        fun refreshPopular() {
            popularLoadJob?.cancel()

            val startPage =
                if (_uiState.value.popularHasMore) {
                    popularNextPage
                } else {
                    PopularVideoPage()
                }
            val hadItems = _uiState.value.popularItems.isNotEmpty()
            _uiState.update {
                it.copy(
                    popularLoading = true,
                    popularRefreshing = true,
                    popularError = false,
                )
            }
            val requestId = ++popularRequestId

            popularLoadJob =
                viewModelScope.launch {
                    try {
                        var failed = false
                        var data: PopularVideoData? = null

                        runSuspendCatching {
                            withTimeout(LOAD_TIMEOUT_MS) {
                                recommendVideoRepository.getPopularVideos(
                                    page = startPage,
                                    preferApiType = prefApiType(),
                                )
                            }
                        }.onSuccess { result ->
                            data = result
                        }.onFailure { error ->
                            logger.error(error) { "Failed to refresh popular videos" }
                            failed = true
                        }

                        if (!failed && data?.list.isNullOrEmpty() && startPage != PopularVideoPage()) {
                            logger.debug { "refreshPopular hit empty page $startPage, wrapping around to page 1" }
                            runSuspendCatching {
                                withTimeout(LOAD_TIMEOUT_MS) {
                                    recommendVideoRepository.getPopularVideos(
                                        page = PopularVideoPage(),
                                        preferApiType = prefApiType(),
                                    )
                                }
                            }.onSuccess { wrapped ->
                                data = wrapped
                            }.onFailure { error ->
                                logger.error(error) { "Failed to wrap-around refresh popular videos" }
                                failed = true
                            }
                        }

                        val fetched = data
                        if (failed) {
                            if (hadItems) {
                                _toastEvents.tryEmit("热门刷新失败，请稍后重试")
                            } else {
                                _uiState.update { it.copy(popularError = true) }
                            }
                        } else if (fetched != null && fetched.list.isNotEmpty()) {
                            popularNextPage = fetched.nextPage
                            _uiState.update { state ->
                                val nextHero =
                                    if (state.heroShowcase == null ||
                                        state.heroShowcase.sourceShelfTitle == SHELF_TITLE_POPULAR
                                    ) {
                                        buildSeedHeroFromUgc(fetched.list.first(), SHELF_TITLE_POPULAR)
                                    } else {
                                        state.heroShowcase
                                    }
                                state.copy(
                                    popularItems = fetched.list,
                                    popularHasMore = !fetched.noMore,
                                    popularRefreshVersion = state.popularRefreshVersion + 1,
                                    heroShowcase = nextHero,
                                )
                            }
                        } else if (fetched != null) {
                            _uiState.update { it.copy(popularHasMore = !fetched.noMore) }
                            if (hadItems) {
                                _toastEvents.tryEmit("暂无更多热门内容")
                            }
                        }
                    } finally {
                        if (popularRequestId == requestId) {
                            _uiState.update {
                                it.copy(
                                    popularLoading = false,
                                    popularRefreshing = false,
                                )
                            }
                        }
                    }
                }
        }

        /**
         * 加载更多动态视频。
         *
         * 需要登录，未登录时不执行。
         * 超过 [LOAD_TIMEOUT_MS] 未返回时标记为加载失败。
         */
        fun loadDynamic() {
            if (!_uiState.value.isLogin) return
            val current = _uiState.value
            if (current.dynamicLoading || !current.dynamicHasMore) return

            _uiState.update { it.copy(dynamicLoading = true, dynamicError = false) }
            val requestId = ++dynamicRequestId

            dynamicLoadJob =
                viewModelScope.launch {
                    val nextPage = dynamicCurrentPage + 1
                    try {
                        runSuspendCatching {
                            withTimeout(LOAD_TIMEOUT_MS) {
                                val data =
                                    userRepository.getDynamicVideos(
                                        page = nextPage,
                                        offset = dynamicHistoryOffset.orEmpty(),
                                        updateBaseline = dynamicUpdateBaseline.orEmpty(),
                                        preferApiType = prefApiType(),
                                    )
                                dynamicCurrentPage = nextPage
                                dynamicHistoryOffset = data.historyOffset
                                dynamicUpdateBaseline = data.updateBaseline
                                _uiState.update {
                                    it.copy(
                                        dynamicItems = it.dynamicItems + data.videos,
                                        dynamicHasMore = data.hasMore,
                                    )
                                }
                            }
                        }.onFailure { error ->
                            logger.error(error) { "Failed to load dynamic videos" }
                            _uiState.update { it.copy(dynamicError = true) }
                        }
                    } finally {
                        if (dynamicRequestId == requestId) {
                            _uiState.update { it.copy(dynamicLoading = false) }
                        }
                    }
                }
        }

        /**
         * 刷新动态视频（向后翻页获取新批次，不重置游标）。
         *
         * 刷新期间保留旧列表避免界面闪烁；到达末尾或返回空页时自动回绕到第 1 页；
         * 请求失败时保留旧列表并发送 Toast 提示（列表为空时置 [HomeUiState.dynamicError]）。
         */
        fun refreshDynamic() {
            if (!_uiState.value.isLogin) return
            dynamicLoadJob?.cancel()

            val shouldWrapImmediately = !_uiState.value.dynamicHasMore
            val targetPage = if (shouldWrapImmediately) 1 else dynamicCurrentPage + 1
            val targetOffset = if (shouldWrapImmediately) "" else dynamicHistoryOffset.orEmpty()
            val targetBaseline = if (shouldWrapImmediately) "" else dynamicUpdateBaseline.orEmpty()
            val hadItems = _uiState.value.dynamicItems.isNotEmpty()
            _uiState.update {
                it.copy(
                    dynamicLoading = true,
                    dynamicRefreshing = true,
                    dynamicError = false,
                )
            }
            val requestId = ++dynamicRequestId

            dynamicLoadJob =
                viewModelScope.launch {
                    try {
                        var failed = false
                        var resolvedPage = targetPage
                        var data: DynamicVideoData? = null

                        runSuspendCatching {
                            withTimeout(LOAD_TIMEOUT_MS) {
                                userRepository.getDynamicVideos(
                                    page = targetPage,
                                    offset = targetOffset,
                                    updateBaseline = targetBaseline,
                                    preferApiType = prefApiType(),
                                )
                            }
                        }.onSuccess { result ->
                            data = result
                        }.onFailure { error ->
                            logger.error(error) { "Failed to refresh dynamic videos" }
                            failed = true
                        }

                        if (!failed && data?.videos.isNullOrEmpty() && targetPage != 1) {
                            logger.debug { "refreshDynamic hit empty page $targetPage, wrapping around to page 1" }
                            resolvedPage = 1
                            runSuspendCatching {
                                withTimeout(LOAD_TIMEOUT_MS) {
                                    userRepository.getDynamicVideos(
                                        page = 1,
                                        offset = "",
                                        updateBaseline = "",
                                        preferApiType = prefApiType(),
                                    )
                                }
                            }.onSuccess { wrapped ->
                                data = wrapped
                            }.onFailure { error ->
                                logger.error(error) { "Failed to wrap-around refresh dynamic videos" }
                                failed = true
                            }
                        }

                        val fetched = data
                        if (failed) {
                            if (hadItems) {
                                _toastEvents.tryEmit("动态刷新失败，请稍后重试")
                            } else {
                                _uiState.update { it.copy(dynamicError = true) }
                            }
                        } else if (fetched != null && fetched.videos.isNotEmpty()) {
                            dynamicCurrentPage = resolvedPage
                            dynamicHistoryOffset = fetched.historyOffset
                            dynamicUpdateBaseline = fetched.updateBaseline
                            _uiState.update { state ->
                                val nextHero =
                                    if (state.heroShowcase?.sourceShelfTitle == SHELF_TITLE_DYNAMICS) {
                                        buildSeedHeroFromDynamic(fetched.videos.first(), SHELF_TITLE_DYNAMICS)
                                    } else {
                                        state.heroShowcase
                                    }
                                state.copy(
                                    dynamicItems = fetched.videos,
                                    dynamicHasMore = fetched.hasMore,
                                    dynamicRefreshVersion = state.dynamicRefreshVersion + 1,
                                    heroShowcase = nextHero,
                                )
                            }
                        } else if (fetched != null) {
                            _uiState.update { it.copy(dynamicHasMore = fetched.hasMore) }
                            if (hadItems) {
                                _toastEvents.tryEmit("暂无更多动态内容")
                            }
                        }
                    } finally {
                        if (dynamicRequestId == requestId) {
                            _uiState.update {
                                it.copy(
                                    dynamicLoading = false,
                                    dynamicRefreshing = false,
                                )
                            }
                        }
                    }
                }
        }

        /**
         * 刷新指定 Tab 的数据。
         *
         * @param tab 目标 Tab。
         */
        fun refresh(tab: dev.frost819.newbv.data.datastore.HomeTopNavItem) {
            when (tab) {
                dev.frost819.newbv.data.datastore.HomeTopNavItem.Recommend -> refreshRecommend()
                dev.frost819.newbv.data.datastore.HomeTopNavItem.Popular -> refreshPopular()
                dev.frost819.newbv.data.datastore.HomeTopNavItem.Dynamics -> refreshDynamic()
            }
        }

        /**
         * 加载指定 Tab 的更多数据。
         *
         * @param tab 目标 Tab。
         */
        fun loadMore(tab: dev.frost819.newbv.data.datastore.HomeTopNavItem) {
            when (tab) {
                dev.frost819.newbv.data.datastore.HomeTopNavItem.Recommend -> loadRecommend()
                dev.frost819.newbv.data.datastore.HomeTopNavItem.Popular -> loadPopular()
                dev.frost819.newbv.data.datastore.HomeTopNavItem.Dynamics -> loadDynamic()
            }
        }

        /**
         * 更新登录状态（登录/登出时调用）。
         */
        fun updateLoginState(isLogin: Boolean) {
            _uiState.update { it.copy(isLogin = isLogin) }
            if (isLogin) {
                if (_uiState.value.dynamicItems.isEmpty()) loadDynamic()
            } else {
                dynamicLoadJob?.cancel()
                ++dynamicRequestId
                dynamicCurrentPage = 0
                dynamicHistoryOffset = null
                dynamicUpdateBaseline = null
                _uiState.update {
                    it.copy(
                        dynamicItems = emptyList(),
                        dynamicLoading = false,
                        dynamicRefreshing = false,
                        dynamicHasMore = true,
                        dynamicError = false,
                        currentUid = 0L,
                    )
                }
            }
        }

        /**
         * 切换用户后重置游标并清空所有列表后重新加载，确保展示新用户的个性化内容。
         *
         * @param uid 新用户 UID。
         */
        private fun onUserSwitched(uid: Long) {
            recommendLoadJob?.cancel()
            popularLoadJob?.cancel()
            dynamicLoadJob?.cancel()
            ++recommendRequestId
            ++popularRequestId
            ++dynamicRequestId
            heroDebounceJob?.cancel()
            heroMetaCache.clear()
            recommendNextPage = RecommendPage()
            popularNextPage = PopularVideoPage()
            dynamicCurrentPage = 0
            dynamicHistoryOffset = null
            dynamicUpdateBaseline = null
            _uiState.update {
                it.copy(
                    currentUid = uid,
                    heroShowcase = null,
                    recommendItems = emptyList(),
                    recommendLoading = false,
                    recommendRefreshing = false,
                    recommendHasMore = true,
                    recommendError = false,
                    popularItems = emptyList(),
                    popularLoading = false,
                    popularRefreshing = false,
                    popularHasMore = true,
                    popularError = false,
                    dynamicItems = emptyList(),
                    dynamicLoading = false,
                    dynamicRefreshing = false,
                    dynamicHasMore = true,
                    dynamicError = false,
                )
            }
            loadRecommend()
            loadPopular()
            loadDynamic()
        }
    }
