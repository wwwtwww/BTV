package dev.frost819.newbv.app.data

import dev.frost819.newbv.app.entity.player.VideoListItem
import dev.frost819.newbv.biliapi.entity.ApiType
import dev.frost819.newbv.biliapi.entity.video.RelatedVideo
import dev.frost819.newbv.biliapi.entity.video.VideoDetail
import dev.frost819.newbv.biliapi.repositories.VideoDetailRepository
import dev.frost819.newbv.biliapi.util.runSuspendCatching
import dev.frost819.newbv.core.log.Loggers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 视频共享状态（播放器与详情页同步）。
 *
 * 合并了交互状态（点赞/投币/收藏）与历史播放进度（cid/时间），
 * 避免多个独立 StateFlow 造成的分散读写。
 *
 * @property aid 视频 AV 号，用于校验状态归属。
 * @property liked 是否已点赞。
 * @property coined 是否已投币。
 * @property favorited 是否已收藏。
 * @property lastPlayedCid 最近播放的 CID。
 * @property lastPlayedTime 最近播放位置（秒），-1 表示已看完。
 */
data class VideoSharedState(
    val aid: Long,
    val liked: Boolean = false,
    val coined: Boolean = false,
    val favorited: Boolean = false,
    val lastPlayedCid: Long = 0L,
    val lastPlayedTime: Int = 0,
)

/**
 * 应用级视频信息共享仓库。
 *
 * 在详情页加载视频详情后，播放器页面通过本仓库获取已缓存的视频列表和详情，
 * 避免重复请求。若播放器直接打开（如从外部入口），则由 [PlayerViewModel] 自行加载。
 *
 * 生命周期：Hilt `@Singleton`，随应用进程存活。
 */
@Singleton
class VideoInfoRepository
    @Inject
    constructor(
        private val videoDetailRepository: VideoDetailRepository,
    ) {
        private val logger = Loggers.get("VideoInfoRepository")

        private val _videoList = MutableStateFlow<List<VideoListItem>>(emptyList())
        val videoList = _videoList.asStateFlow()

        private val _videoDetail = MutableStateFlow<VideoDetail?>(null)
        val videoDetail = _videoDetail.asStateFlow()

        private val _relatedVideos = MutableStateFlow<List<RelatedVideo>>(emptyList())
        val relatedVideos = _relatedVideos.asStateFlow()

        private val _videoSharedState = MutableStateFlow<VideoSharedState?>(null)

        /** 当前视频的共享状态（交互 + 历史）。 */
        val videoSharedState = _videoSharedState.asStateFlow()

        private val detailLoadGeneration = AtomicLong(0L)

        /**
         * 更新视频详情（同步相关视频和共享状态）。
         *
         * 供详情页 ViewModel 在加载完成后调用，确保播放器页面能获取相关视频数据。
         *
         * @param detail 视频详情
         */
        fun updateVideoDetail(detail: VideoDetail) {
            detailLoadGeneration.incrementAndGet()
            _videoDetail.update { detail }
            _relatedVideos.update { detail.relatedVideos }
            _videoSharedState.update {
                VideoSharedState(
                    aid = detail.aid,
                    liked = detail.userActions.like,
                    coined = detail.userActions.coin,
                    favorited = detail.userActions.favorite,
                    lastPlayedCid = detail.history.lastPlayedCid,
                    lastPlayedTime = detail.history.progress,
                )
            }
        }

        /**
         * 加载视频详情并更新共享状态。
         *
         * @param aid 视频 AV 号
         * @param preferApiType 接口类型
         */
        suspend fun loadVideoDetail(
            aid: Long,
            preferApiType: ApiType,
            bvid: String = "",
        ): VideoDetail? {
            val generation = detailLoadGeneration.incrementAndGet()
            return runSuspendCatching {
                val detail = videoDetailRepository.getVideoDetail(aid = aid, preferApiType = preferApiType, bvid = bvid)
                // 只允许最后一次详情请求提交共享状态，避免快速切集时旧响应覆盖当前视频。
                if (generation == detailLoadGeneration.get()) {
                    _videoDetail.update { detail }
                    _relatedVideos.update { detail.relatedVideos }
                    _videoSharedState.update {
                        VideoSharedState(
                            aid = detail.aid,
                            liked = detail.userActions.like,
                            coined = detail.userActions.coin,
                            favorited = detail.userActions.favorite,
                            lastPlayedCid = detail.history.lastPlayedCid,
                            lastPlayedTime = detail.history.progress,
                        )
                    }
                    logger.info { "Loaded video detail: aid=$aid, related=${detail.relatedVideos.size}" }
                }
                detail.takeIf { generation == detailLoadGeneration.get() }
            }.onFailure { e ->
                logger.error(e) { "Failed to load video detail: aid=$aid" }
            }.getOrNull()
        }

        /**
         * 获取属于指定视频会话的播放列表。
         *
         * 共享仓库会被详情页、播放器和相关推荐复用。列表中只要包含当前 AID，
         * 就表示它属于当前播放会话；否则返回空列表，避免沿用上一个播放器会话。
         *
         * @param aid 当前视频 AV 号
         * @return 当前会话的播放列表，AID 不匹配时返回空列表
         */
        fun videoListFor(aid: Long): List<VideoListItem> =
            videoList.value.takeIf { list -> list.any { it.aid == aid } }.orEmpty()

        /**
         * 获取视频同时观看人数文案。
         *
         * 按 [preferApiType] 选择 Web/App 接口。
         * 任何失败（网络错误、接口错误、UP 主关闭展示开关）均返回 null，
         * 调用方应保持现有文案不变，绝不影响播放。
         *
         * @param aid 视频 AV 号
         * @param cid 分 P CID
         * @param preferApiType 接口类型
         * @return 可展示的人数文本；不展示或失败时为 null
         */
        suspend fun getOnlineWatchingText(
            aid: Long,
            cid: Long,
            preferApiType: ApiType,
        ): String? =
            runSuspendCatching {
                videoDetailRepository.getOnlineTotalText(
                    aid = aid,
                    cid = cid,
                    preferApiType = preferApiType,
                )
            }.onFailure { e ->
                logger.error(e) { "Failed to get online total: aid=$aid, cid=$cid" }
            }.getOrNull()

        /**
         * 更新视频列表。
         *
         * @param items 新的视频列表
         */
        fun updateVideoList(items: List<VideoListItem>) {
            _videoList.update { items }
        }

        /**
         * 为列表中的每个视频加载 UGC 分 P 信息。
         *
         * 仅对有多分 P 的视频生效。
         *
         * @param preferApiType 接口类型
         */
        suspend fun updateUgcPages(preferApiType: ApiType) {
            _videoList.update { oldList ->
                oldList.map { item ->
                    runSuspendCatching {
                        val pages = videoDetailRepository.getUgcPages(aid = item.aid, preferApiType = preferApiType)
                        if (pages.size > 1) item.copy(ugcPages = pages) else item
                    }.getOrElse { item }
                }
            }
        }

        /**
         * 更新播放历史（仅历史字段，不影响交互状态）。
         *
         * @param progress 播放进度（秒），-1 表示已看完
         * @param lastPlayedCid 最近播放的 CID
         */
        fun updateHistory(
            progress: Int,
            lastPlayedCid: Long,
        ) {
            _videoSharedState.update { old ->
                old?.copy(lastPlayedCid = lastPlayedCid, lastPlayedTime = progress)
                    ?: VideoSharedState(aid = 0, lastPlayedCid = lastPlayedCid, lastPlayedTime = progress)
            }
        }

        /**
         * 更新视频交互状态（仅交互字段，不影响历史进度），并通知详情页与播放器。
         *
         * @param aid 视频 AV 号
         * @param liked 是否点赞
         * @param coined 是否投币
         * @param favorited 是否收藏
         */
        fun updateVideoActionState(
            aid: Long,
            liked: Boolean? = null,
            coined: Boolean? = null,
            favorited: Boolean? = null,
        ) {
            _videoSharedState.update { old ->
                val current = old?.takeIf { it.aid == aid }
                VideoSharedState(
                    aid = aid,
                    liked = liked ?: current?.liked ?: false,
                    coined = coined ?: current?.coined ?: false,
                    favorited = favorited ?: current?.favorited ?: false,
                    lastPlayedCid = current?.lastPlayedCid ?: 0L,
                    lastPlayedTime = current?.lastPlayedTime ?: 0,
                )
            }
        }

        /** 重置所有状态。 */
        fun reset() {
            detailLoadGeneration.incrementAndGet()
            _videoList.update { emptyList() }
            _videoDetail.update { null }
            _relatedVideos.update { emptyList() }
            _videoSharedState.update { null }
        }
    }
