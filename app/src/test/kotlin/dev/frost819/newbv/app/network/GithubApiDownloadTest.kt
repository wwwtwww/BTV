package dev.frost819.newbv.app.network

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.UnknownHostException

/**
 * [GithubApi] 下载候选链路、故障回退与 APK 校验的单元测试。
 */
class GithubApiDownloadTest {
    private val githubApkUrl =
        "https://github.com/wwwtwww/BTV/releases/download/v0.6.3/BTV_276_0.6.3_release.apk"

    private fun fakeApkBytes(totalSize: Int = 16): ByteArray {
        val bytes = ByteArray(totalSize) { index -> (index and 0xFF).toByte() }
        bytes[0] = 0x50
        bytes[1] = 0x4B
        bytes[2] = 0x03
        bytes[3] = 0x04
        return bytes
    }

    @Test
    fun `buildDownloadCandidateUrls puts official GitHub URL first followed by fallback mirrors`() {
        val candidates = GithubApi.buildDownloadCandidateUrls(githubApkUrl)

        assertThat(candidates)
            .containsExactly(
                githubApkUrl,
                "https://gh-proxy.org/$githubApkUrl",
                "https://gh-proxy.com/$githubApkUrl",
                "https://ghproxy.net/$githubApkUrl",
            ).inOrder()
    }

    @Test
    fun `buildDownloadCandidateUrls does not wrap non-GitHub URLs with mirrors`() {
        val customUrl = "https://cdn.example.com/app.apk"
        val candidates = GithubApi.buildDownloadCandidateUrls(customUrl)

        assertThat(candidates).containsExactly(customUrl)
    }

    @Test
    fun `downloadUpdateWithFallback succeeds on first direct URL with valid APK header and size`(
        @TempDir tempDir: File,
    ) {
        runTest {
            val target = File(tempDir, "btv.apk")
            val apkBytes = fakeApkBytes(totalSize = 32)
            val attempted = mutableListOf<String>()

            GithubApi.downloadUpdateWithFallback(
                downloadUrl = githubApkUrl,
                file = target,
                expectedSize = apkBytes.size.toLong(),
                candidateUrls = listOf(githubApkUrl, "https://gh-proxy.org/$githubApkUrl"),
                downloader = { url, partFile, onProgress ->
                    attempted.add(url)
                    partFile.writeBytes(apkBytes)
                    onProgress(apkBytes.size.toLong(), apkBytes.size.toLong())
                },
            )

            assertThat(attempted).containsExactly(githubApkUrl)
            assertThat(target.exists()).isTrue()
            assertThat(target.readBytes()).isEqualTo(apkBytes)
            assertThat(File(tempDir, "btv.apk.part").exists()).isFalse()
        }
    }

    @Test
    fun `downloadUpdateWithFallback falls back to mirror when direct URL fails DNS`(
        @TempDir tempDir: File,
    ) {
        runTest {
            val target = File(tempDir, "btv.apk")
            val mirrorUrl = "https://gh-proxy.org/$githubApkUrl"
            val apkBytes = fakeApkBytes(totalSize = 24)
            val attempted = mutableListOf<String>()

            GithubApi.downloadUpdateWithFallback(
                downloadUrl = githubApkUrl,
                file = target,
                expectedSize = apkBytes.size.toLong(),
                candidateUrls = listOf(githubApkUrl, mirrorUrl),
                downloader = { url, partFile, _ ->
                    attempted.add(url)
                    if (url == githubApkUrl) {
                        throw UnknownHostException("Unable to resolve host github.com")
                    }
                    partFile.writeBytes(apkBytes)
                },
            )

            assertThat(attempted).containsExactly(githubApkUrl, mirrorUrl).inOrder()
            assertThat(target.exists()).isTrue()
            assertThat(target.readBytes()).isEqualTo(apkBytes)
            assertThat(File(tempDir, "btv.apk.part").exists()).isFalse()
        }
    }

    @Test
    fun `downloadUpdateWithFallback skips mirror returning HTML error page and succeeds on valid APK`(
        @TempDir tempDir: File,
    ) {
        runTest {
            val target = File(tempDir, "btv.apk")
            val mirror1 = "https://gh-proxy.org/$githubApkUrl"
            val mirror2 = "https://ghproxy.net/$githubApkUrl"
            val apkBytes = fakeApkBytes(totalSize = 20)
            val attempted = mutableListOf<String>()

            GithubApi.downloadUpdateWithFallback(
                downloadUrl = githubApkUrl,
                file = target,
                expectedSize = apkBytes.size.toLong(),
                candidateUrls = listOf(mirror1, mirror2),
                downloader = { url, partFile, _ ->
                    attempted.add(url)
                    if (url == mirror1) {
                        partFile.writeText("<html>403 Forbidden</html>")
                    } else {
                        partFile.writeBytes(apkBytes)
                    }
                },
            )

            assertThat(attempted).containsExactly(mirror1, mirror2).inOrder()
            assertThat(target.readBytes()).isEqualTo(apkBytes)
            assertThat(File(tempDir, "btv.apk.part").exists()).isFalse()
        }
    }

    @Test
    fun `downloadUpdateWithFallback rejects truncated file when size does not match expectedSize`(
        @TempDir tempDir: File,
    ) {
        runTest {
            val target = File(tempDir, "btv.apk")
            val mirrorUrl = "https://gh-proxy.org/$githubApkUrl"
            val truncatedBytes = fakeApkBytes(totalSize = 8)
            val fullBytes = fakeApkBytes(totalSize = 16)
            val attempted = mutableListOf<String>()

            GithubApi.downloadUpdateWithFallback(
                downloadUrl = githubApkUrl,
                file = target,
                expectedSize = fullBytes.size.toLong(),
                candidateUrls = listOf(githubApkUrl, mirrorUrl),
                downloader = { url, partFile, _ ->
                    attempted.add(url)
                    if (url == githubApkUrl) {
                        partFile.writeBytes(truncatedBytes)
                    } else {
                        partFile.writeBytes(fullBytes)
                    }
                },
            )

            assertThat(attempted).containsExactly(githubApkUrl, mirrorUrl).inOrder()
            assertThat(target.readBytes()).isEqualTo(fullBytes)
        }
    }

    @Test
    fun `downloadUpdateWithFallback throws aggregated IOException and cleans up files when all candidates fail`(
        @TempDir tempDir: File,
    ) {
        runTest {
            val target = File(tempDir, "btv.apk")
            val mirrorUrl = "https://gh-proxy.com/$githubApkUrl"

            var thrown: IOException? = null
            try {
                GithubApi.downloadUpdateWithFallback(
                    downloadUrl = githubApkUrl,
                    file = target,
                    expectedSize = 16L,
                    candidateUrls = listOf(githubApkUrl, mirrorUrl),
                    downloader = { url, partFile, _ ->
                        partFile.writeText("partial")
                        throw UnknownHostException("dns failed for $url")
                    },
                )
            } catch (error: IOException) {
                thrown = error
            }

            assertThat(thrown).isNotNull()
            assertThat(thrown?.message).contains("github.com")
            assertThat(thrown?.message).contains("gh-proxy.com")
            assertThat(target.exists()).isFalse()
            assertThat(File(tempDir, "btv.apk.part").exists()).isFalse()
        }
    }

    @Test
    fun `downloadUpdateWithFallback rethrows CancellationException immediately without trying remaining candidates`(
        @TempDir tempDir: File,
    ) {
        runTest {
            val target = File(tempDir, "btv.apk")
            val mirrorUrl = "https://gh-proxy.org/$githubApkUrl"
            val attempted = mutableListOf<String>()

            var thrown: CancellationException? = null
            try {
                GithubApi.downloadUpdateWithFallback(
                    downloadUrl = githubApkUrl,
                    file = target,
                    candidateUrls = listOf(githubApkUrl, mirrorUrl),
                    downloader = { url, partFile, _ ->
                        attempted.add(url)
                        partFile.writeText("partial")
                        throw CancellationException("user cancelled")
                    },
                )
            } catch (error: CancellationException) {
                thrown = error
            }

            assertThat(thrown).isNotNull()
            assertThat(attempted).containsExactly(githubApkUrl)
            assertThat(target.exists()).isFalse()
            assertThat(File(tempDir, "btv.apk.part").exists()).isFalse()
        }
    }

    @Test
    fun `downloadUpdateWithFallback fills missing total from expectedSize in progress callbacks`(
        @TempDir tempDir: File,
    ) {
        runTest {
            val target = File(tempDir, "btv.apk")
            val apkBytes = fakeApkBytes(totalSize = 16)
            val progressUpdates = mutableListOf<Pair<Long, Long>>()

            GithubApi.downloadUpdateWithFallback(
                downloadUrl = githubApkUrl,
                file = target,
                expectedSize = 16L,
                onProgress = { downloaded, total ->
                    progressUpdates.add(downloaded to total)
                },
                candidateUrls = listOf(githubApkUrl),
                downloader = { _, partFile, onProgress ->
                    onProgress(8L, 0L)
                    partFile.writeBytes(apkBytes)
                    onProgress(16L, 0L)
                },
            )

            assertThat(progressUpdates)
                .containsExactly(
                    0L to 16L,
                    8L to 16L,
                    16L to 16L,
                ).inOrder()
        }
    }

    @Test
    fun `validateResponseContentLength rejects mismatched header length and allows null or matching length`() {
        GithubApi.validateResponseContentLength(contentLength = null, expectedSize = 16L)
        GithubApi.validateResponseContentLength(contentLength = -1L, expectedSize = 16L)
        GithubApi.validateResponseContentLength(contentLength = 16L, expectedSize = 16L)
        GithubApi.validateResponseContentLength(contentLength = 512L, expectedSize = null)

        var mismatchError: IOException? = null
        try {
            GithubApi.validateResponseContentLength(contentLength = 512L, expectedSize = 16L)
        } catch (error: IOException) {
            mismatchError = error
        }
        assertThat(mismatchError).isNotNull()
        assertThat(mismatchError?.message).contains("16")
        assertThat(mismatchError?.message).contains("512")

        var zeroLengthError: IOException? = null
        try {
            GithubApi.validateResponseContentLength(contentLength = 0L, expectedSize = 16L)
        } catch (error: IOException) {
            zeroLengthError = error
        }
        assertThat(zeroLengthError).isNotNull()
    }

    @Test
    fun `downloadUpdateWithFallback keeps expectedSize as progress total even when mirror reports smaller total`(
        @TempDir tempDir: File,
    ) {
        runTest {
            val target = File(tempDir, "btv.apk")
            val mirror1 = "https://gh-proxy.org/$githubApkUrl"
            val mirror2 = "https://ghproxy.net/$githubApkUrl"
            val apkBytes = fakeApkBytes(totalSize = 32)
            val progressUpdates = mutableListOf<Pair<Long, Long>>()

            GithubApi.downloadUpdateWithFallback(
                downloadUrl = githubApkUrl,
                file = target,
                expectedSize = 32L,
                onProgress = { downloaded, total ->
                    progressUpdates.add(downloaded to total)
                },
                candidateUrls = listOf(mirror1, mirror2),
                downloader = { url, partFile, onProgress ->
                    if (url == mirror1) {
                        onProgress(12L, 12L)
                        partFile.writeText("<html>error</html>")
                    } else {
                        partFile.writeBytes(apkBytes)
                        onProgress(32L, 32L)
                    }
                },
            )

            assertThat(progressUpdates)
                .containsExactly(
                    0L to 32L,
                    12L to 32L,
                    0L to 32L,
                    32L to 32L,
                ).inOrder()
        }
    }

    @Test
    fun `downloadUpdateWithFallback preserves server total when expectedSize is null`(
        @TempDir tempDir: File,
    ) {
        runTest {
            val target = File(tempDir, "btv.apk")
            val apkBytes = fakeApkBytes(totalSize = 16)
            val progressUpdates = mutableListOf<Pair<Long, Long>>()

            GithubApi.downloadUpdateWithFallback(
                downloadUrl = githubApkUrl,
                file = target,
                expectedSize = null,
                onProgress = { downloaded, total ->
                    progressUpdates.add(downloaded to total)
                },
                candidateUrls = listOf(githubApkUrl),
                downloader = { _, partFile, onProgress ->
                    onProgress(8L, 16L)
                    partFile.writeBytes(apkBytes)
                    onProgress(16L, 16L)
                },
            )

            assertThat(progressUpdates)
                .containsExactly(
                    0L to 0L,
                    8L to 16L,
                    16L to 16L,
                ).inOrder()
        }
    }

    @Test
    fun `downloadUpdateWithFallback stops immediately when job is cancelled and downloader throws IOException`(
        @TempDir tempDir: File,
    ) {
        runTest {
            val target = File(tempDir, "btv.apk")
            val mirrorUrl = "https://gh-proxy.org/$githubApkUrl"
            val attempted = mutableListOf<String>()
            var thrown: CancellationException? = null

            val job =
                launch {
                    try {
                        GithubApi.downloadUpdateWithFallback(
                            downloadUrl = githubApkUrl,
                            file = target,
                            candidateUrls = listOf(githubApkUrl, mirrorUrl),
                            downloader = { url, partFile, _ ->
                                attempted.add(url)
                                partFile.writeText("partial")
                                this@launch.cancel()
                                throw IOException("Canceled")
                            },
                        )
                    } catch (error: CancellationException) {
                        thrown = error
                    }
                }
            job.join()

            assertThat(thrown).isNotNull()
            assertThat(attempted).containsExactly(githubApkUrl)
            assertThat(File(tempDir, "btv.apk.part").exists()).isFalse()
        }
    }

    @Test
    fun `downloadUpdateWithFallback preserves pre-existing target file when all candidates fail`(
        @TempDir tempDir: File,
    ) {
        runTest {
            val target = File(tempDir, "btv.apk")
            val existingBytes = fakeApkBytes(totalSize = 24)
            target.writeBytes(existingBytes)
            val mirrorUrl = "https://gh-proxy.com/$githubApkUrl"

            var thrown: IOException? = null
            try {
                GithubApi.downloadUpdateWithFallback(
                    downloadUrl = githubApkUrl,
                    file = target,
                    expectedSize = existingBytes.size.toLong(),
                    candidateUrls = listOf(githubApkUrl, mirrorUrl),
                    downloader = { url, partFile, _ ->
                        partFile.writeText("partial")
                        throw UnknownHostException("dns failed for $url")
                    },
                )
            } catch (error: IOException) {
                thrown = error
            }

            assertThat(thrown).isNotNull()
            assertThat(target.exists()).isTrue()
            assertThat(target.readBytes()).isEqualTo(existingBytes)
            assertThat(File(tempDir, "btv.apk.part").exists()).isFalse()
        }
    }
}
