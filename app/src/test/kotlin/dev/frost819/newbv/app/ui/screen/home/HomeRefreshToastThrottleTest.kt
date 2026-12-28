package dev.frost819.newbv.app.ui.screen.home

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * 首页刷新提示 Toast 节流判定逻辑的单元测试。
 */
class HomeRefreshToastThrottleTest {
    @Test
    fun `first toast is always allowed even when elapsedRealtime is zero`() {
        assertThat(shouldShowRefreshToast(nowMs = 0L, lastShownMs = null)).isTrue()
    }

    @Test
    fun `toast within cooldown window is suppressed`() {
        assertThat(shouldShowRefreshToast(nowMs = 1_999L, lastShownMs = 0L)).isFalse()
    }

    @Test
    fun `toast at or after cooldown boundary is allowed`() {
        assertThat(shouldShowRefreshToast(nowMs = 2_000L, lastShownMs = 0L)).isTrue()
        assertThat(shouldShowRefreshToast(nowMs = 5_000L, lastShownMs = 2_000L)).isTrue()
    }
}
