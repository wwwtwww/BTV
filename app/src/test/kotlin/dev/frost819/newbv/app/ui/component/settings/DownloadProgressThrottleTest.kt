package dev.frost819.newbv.app.ui.component.settings

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * [DownloadProgressState] 与 [DownloadProgressThrottle] 的单元测试。
 */
class DownloadProgressThrottleTest {
    @Test
    fun `DownloadProgressState from clamps invalid and out-of-range values`() {
        // Given & When
        val negativeState = DownloadProgressState.from(downloadedBytes = -10L, totalBytes = -5L)
        val unknownTotalState = DownloadProgressState.from(downloadedBytes = 1024L, totalBytes = 0L)
        val overflowState = DownloadProgressState.from(downloadedBytes = 200L, totalBytes = 100L)
        val normalState = DownloadProgressState.from(downloadedBytes = 25L, totalBytes = 100L)

        // Then
        assertThat(negativeState).isEqualTo(DownloadProgressState(0L, 0L, 0f))
        assertThat(unknownTotalState).isEqualTo(DownloadProgressState(1024L, 0L, 0f))
        assertThat(overflowState).isEqualTo(DownloadProgressState(200L, 100L, 1f))
        assertThat(normalState).isEqualTo(DownloadProgressState(25L, 100L, 0.25f))
    }

    @Test
    fun `accept emits first update, throttles intermediate chunks, and emits after interval`() {
        // Given
        var now = 0L
        val throttle = DownloadProgressThrottle(minIntervalMs = 80L, nowMs = { now })

        // When
        val first = throttle.accept(downloadedBytes = 0L, totalBytes = 100L)
        now = 20L
        val throttled1 = throttle.accept(downloadedBytes = 10L, totalBytes = 100L)
        now = 79L
        val throttled2 = throttle.accept(downloadedBytes = 20L, totalBytes = 100L)
        now = 80L
        val emittedAfterInterval = throttle.accept(downloadedBytes = 30L, totalBytes = 100L)

        // Then
        assertThat(first).isEqualTo(DownloadProgressState(0L, 100L, 0f))
        assertThat(throttled1).isNull()
        assertThat(throttled2).isNull()
        assertThat(emittedAfterInterval).isEqualTo(DownloadProgressState(30L, 100L, 0.3f))
    }

    @Test
    fun `accept suppresses duplicate progress snapshots`() {
        // Given
        var now = 0L
        val throttle = DownloadProgressThrottle(minIntervalMs = 80L, nowMs = { now })

        // When
        val first = throttle.accept(downloadedBytes = 40L, totalBytes = 100L)
        now = 200L
        val duplicate = throttle.accept(downloadedBytes = 40L, totalBytes = 100L)

        // Then
        assertThat(first).isEqualTo(DownloadProgressState(40L, 100L, 0.4f))
        assertThat(duplicate).isNull()
    }

    @Test
    fun `accept immediately emits boundary events for total revealed, reset, and completion`() {
        // Given
        var now = 0L
        val throttle = DownloadProgressThrottle(minIntervalMs = 80L, nowMs = { now })

        // When
        val initialUnknownTotal = throttle.accept(downloadedBytes = 10L, totalBytes = 0L)
        now = 5L
        val totalRevealed = throttle.accept(downloadedBytes = 20L, totalBytes = 100L)
        now = 10L
        val resetForFallback = throttle.accept(downloadedBytes = 0L, totalBytes = 100L)
        now = 15L
        val completed = throttle.accept(downloadedBytes = 100L, totalBytes = 100L)

        // Then
        assertThat(initialUnknownTotal).isEqualTo(DownloadProgressState(10L, 0L, 0f))
        assertThat(totalRevealed).isEqualTo(DownloadProgressState(20L, 100L, 0.2f))
        assertThat(resetForFallback).isEqualTo(DownloadProgressState(0L, 100L, 0f))
        assertThat(completed).isEqualTo(DownloadProgressState(100L, 100L, 1f))
    }
}
