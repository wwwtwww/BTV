package dev.frost819.newbv.app.ui.screen.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForwardIos
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import dev.frost819.newbv.app.ui.component.FocusSaver
import dev.frost819.newbv.app.ui.component.focusSaverItem
import dev.frost819.newbv.app.ui.component.videocard.SmallVideoCard
import dev.frost819.newbv.app.ui.component.videocard.VideoCardData
import dev.frost819.newbv.core.focus.TvFocusDefaults
import dev.frost819.newbv.core.log.Logger
import dev.frost819.newbv.core.log.Loggers
import dev.frost819.newbv.core.theme.BVShape
import kotlinx.coroutines.flow.distinctUntilChanged

private val shelfLogger = Loggers.get("HomeShelfRow")

/**
 * 按 [VideoCardData.avid] 对泳道卡片进行保序去重。
 */
internal fun deduplicateShelfItems(items: List<VideoCardData>): List<VideoCardData> = items.distinctBy { it.avid }

/**
 * 当泳道去重前后数量存在差异时输出 Debug 日志，辅助排查服务端重复下发或客户端分页拼接问题。
 */
internal fun logShelfDeduplicationIfNeeded(
    title: String,
    rawCount: Int,
    distinctCount: Int,
    logger: Logger = shelfLogger,
) {
    if (distinctCount != rawCount) {
        logger.debug { "Shelf '$title': deduplicated $rawCount -> $distinctCount" }
    }
}

/**
 * YouTube TV 风格横向内容泳道（Horizontal Shelf）。
 *
 * 包含行标题栏与横向滚动的视频卡片行。
 * 支持右滑预加载、即点即播、上下文菜单以及获焦联动顶部 Hero Showcase。
 *
 * @param modifier 修饰符。
 * @param shelfKey 泳道唯一标识（用于焦点记忆与列表 key）。
 * @param title 泳道标题（如"为你推荐"、"今日热门"）。
 * @param items 卡片列表数据。
 * @param onVideoClick 点击视频卡片（直接起播）。
 * @param onGoToDetailPage 详情页回调。
 * @param onGoToUpPage UP 主页回调。
 * @param onAddWatchLater 添加到稍后再看。
 * @param onCardFocused 卡片获得焦点时的回调（用于驱动顶部 Hero 看板防抖切换）。
 * @param onSeeAllClick 查看全部回调（点击切换至对应单分类瀑布流）。
 * @param onLoadMore 滑动到末端时预加载回调。
 * @param hasMore 是否仍有更多数据可加载。
 * @param refreshVersion 刷新版本号；递增时自动滚动回行首。
 * @param focusSaver 焦点记忆器。
 */
@Composable
fun HomeShelfRow(
    modifier: Modifier = Modifier,
    shelfKey: String,
    title: String,
    items: List<VideoCardData>,
    onVideoClick: (VideoCardData) -> Unit,
    onGoToDetailPage: (VideoCardData) -> Unit,
    onGoToUpPage: ((mid: Long, name: String) -> Unit)? = null,
    onAddWatchLater: (aid: Long) -> Unit,
    onCardFocused: ((VideoCardData) -> Unit)? = null,
    onSeeAllClick: (() -> Unit)? = null,
    onLoadMore: (() -> Unit)? = null,
    hasMore: Boolean = true,
    refreshVersion: Int = 0,
    focusSaver: FocusSaver? = null,
) {
    if (items.isEmpty()) return

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 行头部：标题
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        // 水平滑动卡片列表
        // 推荐流刷新后顺序会变化：先按 avid 去重（防止重复 key 崩溃），
        // key 与焦点记忆均使用 avid 稳定标识（而非 index），
        // 否则刷新会导致整行卡片无法复用、焦点恢复指向“位置”而非“原视频”。
        val distinctItems = remember(items) { deduplicateShelfItems(items) }
        LaunchedEffect(items, title) {
            logShelfDeduplicationIfNeeded(
                title = title,
                rawCount = items.size,
                distinctCount = distinctItems.size,
            )
        }
        val listState = rememberLazyListState()

        var lastHandledRefreshVersion by rememberSaveable(shelfKey) { mutableIntStateOf(refreshVersion) }

        LaunchedEffect(refreshVersion) {
            if (refreshVersion != lastHandledRefreshVersion) {
                lastHandledRefreshVersion = refreshVersion
                listState.scrollToItem(0)
            }
        }

        // 行级滑动预加载监听：滑动到距离末尾 4 项时自动触发，记录已触发的列表长度避免重组/重入重复请求
        if (onLoadMore != null) {
            var lastTriggeredSize by remember(refreshVersion) { mutableIntStateOf(0) }
            LaunchedEffect(listState, distinctItems.size) {
                snapshotFlow {
                    val lastVisible =
                        listState.layoutInfo.visibleItemsInfo
                            .lastOrNull()
                            ?.index ?: -1
                    lastVisible to distinctItems.size
                }.distinctUntilChanged()
                    .collect { (lastVisible, size) ->
                        if (size > 0 && lastVisible >= size - 4 && size != lastTriggeredSize) {
                            lastTriggeredSize = size
                            onLoadMore()
                        }
                    }
            }
        }

        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(horizontal = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            itemsIndexed(
                items = distinctItems,
                key = { _, item -> "${shelfKey}_${item.avid}" },
            ) { _, item ->
                var hasCardFocus by remember { mutableStateOf(false) }
                val baseModifier =
                    if (focusSaver != null) {
                        Modifier
                            .width(260.dp)
                            .focusSaverItem(focusSaver, "${shelfKey}_${item.avid}")
                    } else {
                        Modifier.width(260.dp)
                    }
                val itemModifier =
                    baseModifier.onFocusChanged { focusState ->
                        val nowFocused = focusState.hasFocus
                        if (nowFocused && !hasCardFocus) {
                            onCardFocused?.invoke(item)
                        }
                        hasCardFocus = nowFocused
                    }

                SmallVideoCard(
                    modifier = itemModifier,
                    data = item,
                    onClick = { onVideoClick(item) },
                    onGoToDetailPage = { onGoToDetailPage(item) },
                    onGoToUpPage =
                        item.upMid?.let { mid ->
                            { onGoToUpPage?.invoke(mid, item.upName) }
                        },
                    onAddWatchLater = { onAddWatchLater(item.avid) },
                )
            }

            if (onSeeAllClick != null && distinctItems.isNotEmpty()) {
                item(key = "${shelfKey}_see_all") {
                    val seeAllModifier =
                        if (focusSaver != null) {
                            Modifier
                                .width(260.dp)
                                .focusSaverItem(focusSaver, "${shelfKey}_see_all")
                        } else {
                            Modifier.width(260.dp)
                        }
                    SeeAllShelfCard(
                        modifier = seeAllModifier,
                        title = title,
                        onClick = onSeeAllClick,
                    )
                }
            } else if (!hasMore && distinctItems.isNotEmpty()) {
                item(key = "${shelfKey}_no_more") {
                    Box(
                        modifier =
                            Modifier
                                .width(120.dp)
                                .height(160.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "没有更多了",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 泳道末尾的「查看全部」卡片。
 *
 * 与 [SmallVideoCard] 封面区域保持等宽 (260dp) 与 16:10 比例对齐，
 * 仅在卡片内提供圆环向右箭头与「查看全部」文案，避免卡片内外文案重复造成大屏视觉噪音。
 *
 * @param modifier 外部修饰符。
 * @param title 泳道标题（如"为你推荐"、"今日热门"，用于无障碍语义描述）。
 * @param onClick 点击回调（进入单分类瀑布流）。
 */
@Composable
fun SeeAllShelfCard(
    modifier: Modifier = Modifier,
    title: String,
    onClick: () -> Unit,
) {
    Card(
        onClick = onClick,
        modifier =
            modifier
                .fillMaxWidth()
                .aspectRatio(1.6f),
        shape = CardDefaults.shape(BVShape.large),
        scale = CardDefaults.scale(focusedScale = 1.06f),
        colors =
            CardDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
        border = TvFocusDefaults.cardBorder(),
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(48.dp)
                            .clip(BVShape.pill)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowForwardIos,
                        contentDescription = "查看全部$title",
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    text = "查看全部",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
