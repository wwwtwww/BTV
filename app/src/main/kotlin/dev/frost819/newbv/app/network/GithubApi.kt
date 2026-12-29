package dev.frost819.newbv.app.network

import dev.frost819.newbv.app.network.entity.GithubRelease
import dev.frost819.newbv.app.network.entity.findApkAsset
import dev.frost819.newbv.biliapi.util.runSuspendCatching
import dev.frost819.newbv.core.log.Loggers
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.BrowserUserAgent
import io.ktor.client.plugins.compression.ContentEncoding
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.onDownload
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.URLProtocol
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.jvm.javaio.copyTo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * GitHub Releases API 封装。
 *
 * 用于检查更新和下载 APK。仓库地址：`wwwtwww/BTV`。
 * 下载优先直连 GitHub 官方地址，失败时自动按顺序回退多个公开镜像节点，并对写入内容执行 APK 头与大小校验。
 */
object GithubApi {
    private val logger = Loggers.get("GithubApi")
    private const val OWNER = "wwwtwww"
    private const val REPO = "BTV"

    private const val API_CONNECT_TIMEOUT_SECONDS = 10L
    private const val API_READ_TIMEOUT_SECONDS = 15L
    private const val DOWNLOAD_CONNECT_TIMEOUT_SECONDS = 8L
    private const val DOWNLOAD_READ_TIMEOUT_SECONDS = 30L
    private const val DOWNLOAD_WRITE_TIMEOUT_SECONDS = 15L

    /** ZIP / APK 文件头魔数（`PK\x03\x04`）。 */
    private val APK_ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

    /** GitHub 直连失败时的备用加速镜像前缀（按优先级排序）。 */
    private val FALLBACK_MIRROR_PREFIXES =
        listOf(
            "https://gh-proxy.org/",
            "https://gh-proxy.com/",
            "https://ghproxy.net/",
        )

    private val json =
        Json {
            coerceInputValues = true
            ignoreUnknownKeys = true
            prettyPrint = true
        }

    private val client: HttpClient =
        HttpClient(OkHttp) {
            engine {
                config {
                    connectTimeout(API_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    readTimeout(API_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
            }
            BrowserUserAgent()
            install(ContentNegotiation) {
                json(json)
            }
            install(ContentEncoding) {
                deflate(1.0f)
                gzip(0.9f)
            }
            defaultRequest {
                url {
                    protocol = URLProtocol.HTTPS
                    host = "api.github.com"
                }
            }
        }

    private val downloadClient: HttpClient =
        HttpClient(OkHttp) {
            engine {
                config {
                    connectTimeout(DOWNLOAD_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    readTimeout(DOWNLOAD_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    writeTimeout(DOWNLOAD_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    followRedirects(true)
                    followSslRedirects(true)
                }
            }
            BrowserUserAgent()
        }

    /** 获取最新 Release（非预发布）。 */
    suspend fun getLatestBuild(): GithubRelease {
        val response = client.get("repos/$OWNER/$REPO/releases/latest").bodyAsText()
        checkErrorMessage(response)
        return json.decodeFromString(response)
    }

    /** 获取所有 Releases。 */
    suspend fun getReleases(
        pageSize: Int = 30,
        page: Int = 1,
    ): List<GithubRelease> {
        val response =
            client
                .get("repos/$OWNER/$REPO/releases") {
                    parameter("per_page", pageSize)
                    parameter("page", page)
                }.bodyAsText()
        checkErrorMessage(response)
        return json.decodeFromString(response)
    }

    /**
     * 下载 Release 中的 APK 附件。
     *
     * @param release Release 信息。
     * @param file 目标文件路径。
     * @param onProgress 下载进度回调（已下载字节, 总字节）。
     */
    suspend fun downloadUpdate(
        release: GithubRelease,
        file: File,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ) {
        val asset =
            release.findApkAsset()
                ?: throw IllegalStateException("未在 Release ${release.tagName} 中找到可用的 APK 附件")
        downloadUpdate(
            downloadUrl = asset.browserDownloadUrl,
            file = file,
            expectedSize = asset.size.toLong().takeIf { it > 0L },
            onProgress = onProgress,
        )
    }

    /**
     * 从指定 URL 下载 APK 安装包，直连失败或校验不通过时自动回退备用镜像。
     *
     * @param downloadUrl 官方 APK 下载地址。
     * @param file 目标文件路径（仅在下载且校验成功后原子写入）。
     * @param expectedSize 期望文件字节数（可选；大于 0 时严格校验）。
     * @param onProgress 下载进度回调（已下载字节, 总字节）。
     */
    suspend fun downloadUpdate(
        downloadUrl: String,
        file: File,
        expectedSize: Long? = null,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ) {
        downloadUpdateWithFallback(
            downloadUrl = downloadUrl,
            file = file,
            expectedSize = expectedSize,
            onProgress = onProgress,
        )
    }

    /**
     * 构建下载候选 URL 列表：始终优先 GitHub 官方直链，仅对 github.com 域名追加备用镜像。
     */
    internal fun buildDownloadCandidateUrls(originalUrl: String): List<String> {
        val isGitHubHost =
            originalUrl.startsWith("https://github.com/", ignoreCase = true) ||
                originalUrl.startsWith("http://github.com/", ignoreCase = true)
        if (!isGitHubHost) return listOf(originalUrl)
        return buildList {
            add(originalUrl)
            FALLBACK_MIRROR_PREFIXES.forEach { prefix ->
                add("$prefix$originalUrl")
            }
        }.distinct()
    }

    /**
     * 在响应头阶段前置校验服务端返回的 `Content-Length` 是否与预期安装包字节数一致。
     *
     * 当响应未携带 `Content-Length`（例如 chunked 分块传输或透明解压后被移除）时放行，
     * 交由下载完成后的 [validateDownloadedApk] 兜底校验。
     */
    internal fun validateResponseContentLength(
        contentLength: Long?,
        expectedSize: Long?,
    ) {
        if (expectedSize == null || expectedSize <= 0L) return
        if (contentLength == null || contentLength < 0L) return
        if (contentLength != expectedSize) {
            throw IOException("响应大小与预期安装包不一致（期望 $expectedSize 字节，响应 $contentLength 字节）")
        }
    }

    /**
     * 校验已下载临时文件是否为合法 APK（ZIP 魔数及可选字节数校验）。
     */
    internal fun validateDownloadedApk(
        file: File,
        expectedSize: Long?,
    ) {
        if (!file.exists() || file.length() < APK_ZIP_MAGIC.size) {
            throw IOException("下载内容不是有效的 APK 安装包（文件为空或过小）")
        }
        val header = ByteArray(APK_ZIP_MAGIC.size)
        val bytesRead = file.inputStream().use { input -> input.read(header) }
        if (bytesRead != APK_ZIP_MAGIC.size || !header.contentEquals(APK_ZIP_MAGIC)) {
            throw IOException("下载内容不是有效的 APK 安装包（文件头校验失败）")
        }
        if (expectedSize != null && expectedSize > 0L && file.length() != expectedSize) {
            throw IOException("安装包大小不完整（期望 $expectedSize 字节，实际 ${file.length()} 字节）")
        }
    }

    /**
     * 按候选顺序尝试下载至 `.part` 临时文件并校验，全部失败时清理并抛出聚合异常。
     */
    internal suspend fun downloadUpdateWithFallback(
        downloadUrl: String,
        file: File,
        expectedSize: Long? = null,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
        candidateUrls: List<String> = buildDownloadCandidateUrls(downloadUrl),
        downloader: suspend (String, File, (Long, Long) -> Unit) -> Unit = { url, targetFile, progress ->
            downloadSingleCandidate(url, targetFile, expectedSize, progress)
        },
    ) {
        if (candidateUrls.isEmpty()) {
            throw IOException("无可用下载地址")
        }
        file.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
        }

        val fixedTotal = expectedSize?.takeIf { it > 0L }
        val normalizedOnProgress: (Long, Long) -> Unit = { downloaded, total ->
            val effectiveTotal = fixedTotal ?: total.takeIf { it > 0L } ?: 0L
            onProgress(downloaded, effectiveTotal)
        }

        val errors = mutableListOf<String>()
        var lastError: Throwable? = null

        for (candidateUrl in candidateUrls) {
            val host = extractHost(candidateUrl)
            val partFile = File(file.parentFile, "${file.name}.part")
            if (partFile.exists()) partFile.delete()
            normalizedOnProgress(0L, expectedSize ?: 0L)

            val attempt =
                try {
                    runSuspendCatching {
                        downloader(candidateUrl, partFile, normalizedOnProgress)
                        validateDownloadedApk(partFile, expectedSize)
                        promotePartFile(partFile, file)
                    }
                } finally {
                    // 无论成功、普通失败还是协程取消，都确保不遗留 .part 临时文件
                    if (partFile.exists()) partFile.delete()
                }

            if (attempt.isSuccess) {
                logger.info { "Downloaded update via $host" }
                return
            }

            // 若协程已被外部取消（如 OkHttp 关闭底层连接抛出 IOException("Canceled")），
            // 立即抛出 CancellationException 终止回退循环，避免误记失败告警或尝试下一镜像。
            currentCoroutineContext().ensureActive()

            val error = attempt.exceptionOrNull()
            if (error != null) {
                logger.warn(error) { "Update download attempt failed for $host" }
            } else {
                logger.warn { "Update download attempt failed for $host" }
            }
            val detail = error?.message?.takeIf { it.isNotBlank() } ?: error?.javaClass?.simpleName ?: "未知错误"
            errors.add("$host: $detail")
            lastError = error
        }

        throw IOException("所有下载通道均失败（${errors.joinToString("；")}）", lastError)
    }

    private suspend fun downloadSingleCandidate(
        url: String,
        targetFile: File,
        expectedSize: Long?,
        onProgress: (Long, Long) -> Unit,
    ) {
        downloadClient
            .prepareRequest {
                url(url)
                onDownload { downloaded, total ->
                    onProgress(downloaded, total ?: 0L)
                }
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    throw IOException("HTTP ${response.status.value} ${response.status.description}")
                }
                validateResponseContentLength(
                    contentLength = response.contentLength(),
                    expectedSize = expectedSize,
                )
                targetFile.outputStream().use { outputStream ->
                    response.bodyAsChannel().copyTo(outputStream)
                }
            }
    }

    private fun promotePartFile(
        partFile: File,
        targetFile: File,
    ) {
        if (targetFile.exists()) targetFile.delete()
        if (partFile.renameTo(targetFile)) return
        try {
            partFile.inputStream().use { input ->
                targetFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        } catch (error: Throwable) {
            if (targetFile.exists()) targetFile.delete()
            throw error
        }
        partFile.delete()
    }

    private fun extractHost(url: String): String =
        runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: url

    private fun checkErrorMessage(data: String) {
        val responseElement = json.parseToJsonElement(data)
        if (responseElement !is JsonObject) return
        val responseObject = responseElement.jsonObject
        if (responseObject["message"] != null) {
            val message = responseObject["message"]?.jsonPrimitive?.content
            if (!message.isNullOrBlank()) {
                error(message)
            }
        }
    }
}
