package dev.frost819.newbv.app.ui.screen.home

import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import dev.frost819.newbv.app.ui.component.FocusSaver
import dev.frost819.newbv.app.util.ToastUtils
import dev.frost819.newbv.app.viewmodel.common.CollectWatchLaterEffects
import dev.frost819.newbv.app.viewmodel.common.WatchLaterViewModel
import dev.frost819.newbv.app.viewmodel.home.HomeViewModel
import dev.frost819.newbv.core.focus.TvFocusDefaults
import dev.frost819.newbv.core.focus.isMenuKey
import dev.frost819.newbv.core.focus.safeRequestFocus
import dev.frost819.newbv.core.focus.touchClickable
import dev.frost819.newbv.core.theme.BVShape
import dev.frost819.newbv.data.datastore.HomeTopNavItem
import dev.frost819.newbv.data.datastore.Prefs

/** 并发刷新失败 Toast 合并节流窗口（毫秒），避免精选页同时失败时连续弹出多条提示。 */
internal const val REFRESH_TOAST_COOLDOWN_MS = 2_000L

/**
 * 判断当前时间点是否允许展示刷新提示 Toast。
 *
 * 使用可空 [lastShownMs] 避免设备刚启动或测试虚拟时钟（`elapsedRealtime() < cooldownMs`）时误吞首条提示。
 */
internal fun shouldShowRefreshToast(
    nowMs: Long,
    lastShownMs: Long?,
    cooldownMs: Long = REFRESH_TOAST_COOLDOWN_MS,
): Boolean = lastShownMs == null || nowMs - lastShownMs >= cooldownMs

/**
 * 主页内容。
 *
 * 采用全站统一的极简文字与黑白滑动指示条顶部导航栏 [HomeFilterChips]，
 * 右侧提供轻量「刷新」按钮；在任意顶部 Tab 按「上」方向键可直达该按钮（不经过后续 Tab 触发切换），
 * 在按钮上按「下」方向键返回当前选中的 Tab。
 * 内容区默认呈现顶部沉浸式 Hero Showcase 舞台与多横向泳道视图 [HomeShelvesContent]，
 * 或无缝切换至单分类沉浸瀑布流。
 *
 * 同时支持通过遥控器「菜单键 (Menu)」（焦点位于顶部导航行时）或重复点击分类 Tab 刷新当前数据；
 * 焦点位于内容区卡片上时菜单键放行给卡片，用于唤起快捷操作弹窗。
 *
 * @param navFocusRequester 顶部导航焦点请求器。
 * @param navController 导航控制器。
 * @param focusSaver 焦点恢复器。
 * @param viewModel 首页 ViewModel。
 */
@Composable
fun HomeContent(
    navFocusRequester: FocusRequester,
    navController: NavController,
    focusSaver: FocusSaver,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val initialTab =
        remember {
            HomeFilterTab.fromHomeTopNavItem(Prefs.firstHomeTopNavItem)
        }
    var selectedTab by rememberSaveable { mutableStateOf(initialTab) }
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val watchLaterViewModel: WatchLaterViewModel = hiltViewModel()
    val context = LocalContext.current

    CollectWatchLaterEffects(watchLaterViewModel)

    LaunchedEffect(viewModel) {
        var lastToastTimeMs: Long? = null
        viewModel.toastEvents.collect { message ->
            val now = SystemClock.elapsedRealtime()
            if (shouldShowRefreshToast(nowMs = now, lastShownMs = lastToastTimeMs)) {
                lastToastTimeMs = now
                ToastUtils.show(context, message)
            }
        }
    }

    // 菜单键刷新仅在焦点位于导航行时生效，避免与内容区卡片的菜单键弹窗冲突
    var chipsHasFocus by remember { mutableStateOf(false) }
    val refreshFocusRequester = remember { FocusRequester() }
    val tabRowFocusRequester = remember { FocusRequester() }

    val isCurrentTabRefreshing =
        when (selectedTab) {
            HomeFilterTab.Featured ->
                uiState.recommendRefreshing || uiState.popularRefreshing || uiState.dynamicRefreshing
            HomeFilterTab.Recommend -> uiState.recommendRefreshing
            HomeFilterTab.Popular -> uiState.popularRefreshing
            HomeFilterTab.Dynamics -> uiState.dynamicRefreshing
        }

    fun refreshCurrentTab(tab: HomeFilterTab) {
        when (tab) {
            HomeFilterTab.Featured -> {
                viewModel.refresh(HomeTopNavItem.Recommend)
                viewModel.refresh(HomeTopNavItem.Popular)
                if (uiState.isLogin) viewModel.refresh(HomeTopNavItem.Dynamics)
            }
            HomeFilterTab.Recommend -> viewModel.refresh(HomeTopNavItem.Recommend)
            HomeFilterTab.Popular -> viewModel.refresh(HomeTopNavItem.Popular)
            HomeFilterTab.Dynamics -> viewModel.refresh(HomeTopNavItem.Dynamics)
        }
    }

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .onPreviewKeyEvent { event ->
                    if (event.isMenuKey() && event.type == KeyEventType.KeyUp && chipsHasFocus) {
                        refreshCurrentTab(selectedTab)
                        navFocusRequester.safeRequestFocus()
                        return@onPreviewKeyEvent true
                    }
                    false
                },
    ) {
        // 全站统一极简文字 + 黑白滑动指示条顶部导航栏
        Box(modifier = Modifier.onFocusChanged { chipsHasFocus = it.hasFocus }) {
            HomeFilterChips(
                selectedTab = selectedTab,
                onTabSelected = { tab ->
                    selectedTab = tab
                    if (tab == HomeFilterTab.Dynamics && uiState.dynamicItems.isEmpty()) {
                        viewModel.loadDynamic()
                    }
                },
                onTabReselected = { tab ->
                    refreshCurrentTab(tab)
                },
                focusRequester = navFocusRequester,
                tabUpFocusRequester = refreshFocusRequester,
                tabRowFocusRequester = tabRowFocusRequester,
                trailingContent = {
                    HomeRefreshButton(
                        modifier =
                            Modifier
                                .focusRequester(refreshFocusRequester)
                                .focusProperties { down = tabRowFocusRequester },
                        isRefreshing = isCurrentTabRefreshing,
                        onClick = { refreshCurrentTab(selectedTab) },
                    )
                },
            )
        }

        // 内容区：综合横向泳道 / 单分类沉浸网格
        Box(modifier = Modifier.weight(1f)) {
            AnimatedContent(
                targetState = selectedTab,
                label = "home-shelves-content",
                transitionSpec = {
                    fadeIn() togetherWith fadeOut()
                },
            ) { tab ->
                when (tab) {
                    HomeFilterTab.Featured ->
                        HomeShelvesContent(
                            viewModel = viewModel,
                            navController = navController,
                            focusSaver = focusSaver,
                            onSelectTab = { selectedTab = it },
                        )

                    HomeFilterTab.Recommend ->
                        RecommendScreen(
                            viewModel = viewModel,
                            navController = navController,
                            focusSaver = focusSaver,
                        )

                    HomeFilterTab.Popular ->
                        PopularScreen(
                            viewModel = viewModel,
                            navController = navController,
                            focusSaver = focusSaver,
                        )

                    HomeFilterTab.Dynamics ->
                        DynamicsScreen(
                            viewModel = viewModel,
                            navController = navController,
                            focusSaver = focusSaver,
                        )
                }
            }
        }
    }
}

/**
 * 首页顶部导航栏右侧轻量「刷新」按钮。
 *
 * 刷新中图标持续旋转并切换文案为「刷新中...」。
 *
 * @param isRefreshing 当前 Tab 是否正在刷新。
 * @param onClick 点击刷新回调。
 */
@Composable
private fun HomeRefreshButton(
    modifier: Modifier = Modifier,
    isRefreshing: Boolean,
    onClick: () -> Unit,
) {
    val rotationAngle =
        if (isRefreshing) {
            val transition = rememberInfiniteTransition(label = "home-refresh-spin")
            val animated by transition.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec =
                    infiniteRepeatable(
                        animation = tween(durationMillis = 800, easing = LinearEasing),
                        repeatMode = RepeatMode.Restart,
                    ),
                label = "home-refresh-angle",
            )
            animated
        } else {
            0f
        }
    val handleClick = { if (!isRefreshing) onClick() }

    Surface(
        modifier = modifier.touchClickable(onClick = handleClick),
        onClick = handleClick,
        shape = ClickableSurfaceDefaults.shape(shape = BVShape.medium),
        scale = TvFocusDefaults.surfaceScale(),
        colors =
            ClickableSurfaceDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                focusedContainerColor = MaterialTheme.colorScheme.primary,
                focusedContentColor = MaterialTheme.colorScheme.onPrimary,
            ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = if (isRefreshing) "刷新中" else "刷新",
                modifier =
                    Modifier
                        .size(16.dp)
                        .graphicsLayer { rotationZ = rotationAngle },
            )
            Text(
                text = if (isRefreshing) "刷新中..." else "刷新",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}
