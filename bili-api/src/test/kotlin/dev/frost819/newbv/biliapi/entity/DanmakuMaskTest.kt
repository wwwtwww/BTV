package dev.frost819.newbv.biliapi.entity

import com.google.common.truth.Truth.assertThat
import dev.frost819.newbv.biliapi.entity.danmaku.DanmakuMask
import dev.frost819.newbv.biliapi.entity.danmaku.DanmakuMaskType
import dev.frost819.newbv.biliapi.entity.danmaku.DanmakuMobMaskFrame
import dev.frost819.newbv.biliapi.entity.danmaku.DanmakuWebMaskFrame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Path
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.math.abs

class DanmakuMaskTest {
    private val webMaskFile = Any::class::class.java.getResource("/35496788838_30_0.webmask")
    private val mobMaskFile = Any::class::class.java.getResource("/35496788838_30_0.mobmask")

    @Test
    fun `parse web mask file`() {
        val maskFile = requireNotNull(webMaskFile)
        val binary = File(maskFile.toURI()).readBytes()
        val mask = DanmakuMask.fromBinary(binary, DanmakuMaskType.WebMask)
        assertThat(mask.segments).isNotEmpty()
        assertThat(mask.segments.first().frames).isNotEmpty()
    }

    @Test
    fun `parse web mask file and output`(
        @TempDir outputDir: Path,
    ) {
        val maskFile = requireNotNull(webMaskFile)
        val binary = File(maskFile.toURI()).readBytes()
        val mask = DanmakuMask.fromBinary(binary, DanmakuMaskType.WebMask)
        val firstSegment = mask.segments.first()
        val sampleFrames = firstSegment.frames.take(3)
        assertThat(sampleFrames).isNotEmpty()

        val dir = outputDir.resolve("0").toFile().apply { mkdirs() }
        sampleFrames.forEach { danmakuMaskFrame ->
            val outFile = File(dir, "${danmakuMaskFrame.range}.svg")
            outFile.writeText((danmakuMaskFrame as DanmakuWebMaskFrame).svg)
            assertThat(outFile.exists()).isTrue()
            assertThat(outFile.readText()).contains("<svg")
        }
    }

    @Test
    fun `parse mob mask file`() {
        val maskFile = requireNotNull(mobMaskFile)
        val binary = File(maskFile.toURI()).readBytes()
        val mask = DanmakuMask.fromBinary(binary, DanmakuMaskType.MobMask)
        assertThat(mask.segments).isNotEmpty()
        assertThat(mask.segments.first().frames).isNotEmpty()
    }

    @Test
    fun `parse mob mask file and output svg`(
        @TempDir outputDir: Path,
    ) {
        // 1. 读取文件
        val maskFile = requireNotNull(mobMaskFile)
        val binary = File(maskFile.toURI()).readBytes()

        // 2. 解析 Mask
        val mask = DanmakuMask.fromBinary(binary, DanmakuMaskType.MobMask)
        val firstSegment = mask.segments.first()
        val sampleFrames = firstSegment.frames.filterIsInstance<DanmakuMobMaskFrame>().take(3)
        assertThat(sampleFrames).isNotEmpty()

        // 3. 准备输出目录（采样前 3 帧验证 SVG + Base64 PNG 转换，避免全量数千帧渲染耗时）
        val dir = outputDir.resolve("0").toFile().apply { mkdirs() }

        sampleFrames.forEach { frame ->
            // 4. 调用转换函数生成 SVG 内容
            val svgContent = convertRawToSvg(frame.width, frame.height, frame.image)

            // 5. 写入并断言文件有效
            val outFile = File(dir, "${frame.range}.svg")
            outFile.writeText(svgContent)
            assertThat(outFile.exists()).isTrue()
            assertThat(svgContent).contains("data:image/png;base64,")
        }
    }

    /**
     * 核心辅助函数：将二进制像素数据转为 SVG (内嵌 Base64 PNG)
     * 利用 java.awt 在单元测试环境下生成图片
     */
    private fun convertRawToSvg(
        width: Int,
        height: Int,
        rawData: ByteArray,
    ): String {
        // --- A. 判定模式 (1-bit vs 8-bit) ---
        // 逻辑同解析器，用于决定如何渲染像素
        val pixelCount = width * height
        val expected1Bit = pixelCount / 8
        val expected8Bit = pixelCount

        val is1Bit = abs(rawData.size - expected1Bit) < abs(rawData.size - expected8Bit)

        // --- B. 创建 BufferedImage ---
        // 为了通用性，我们统一创建 RGB 图片
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)

        // --- C. 填充像素 ---
        if (is1Bit) {
            // === 处理 1-bit 位图 ===
            // 规则：1 byte = 8 pixels, MSB first (高位在前)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val pixelIndex = y * width + x
                    val byteIndex = pixelIndex / 8
                    val bitIndex = 7 - (pixelIndex % 8)

                    if (byteIndex < rawData.size) {
                        // 提取 bit
                        val bit = (rawData[byteIndex].toInt() shr bitIndex) and 1
                        // 1 = 白色 (255), 0 = 黑色 (0)
                        val color = if (bit == 1) 0xFFFFFF else 0x000000
                        image.setRGB(x, y, color)
                    }
                }
            }
        } else {
            // === 处理 8-bit 灰度图 ===
            // 规则：1 byte = 1 pixel (0-255)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val index = y * width + x
                    if (index < rawData.size) {
                        val gray = rawData[index].toInt() and 0xFF
                        // 组装 RGB: R=gray, G=gray, B=gray
                        val rgb = (gray shl 16) or (gray shl 8) or gray
                        image.setRGB(x, y, rgb)
                    }
                }
            }
        }

        // --- D. 转为 PNG 并 Base64 编码 ---
        val outputStream = ByteArrayOutputStream()
        ImageIO.write(image, "png", outputStream)
        val pngBytes = outputStream.toByteArray()

        // 单元测试运行在 PC JVM 上，可以直接用 java.util.Base64
        val base64Png = Base64.getEncoder().encodeToString(pngBytes)

        // --- E. 拼接 SVG 字符串 ---
        // image-rendering="pixelated" 保证低分辨率 mask 放大时不模糊
        return """
            <svg width="$width" height="$height" version="1.1" xmlns="http://www.w3.org/2000/svg">
                <rect width="100%" height="100%" fill="red" />
                <image width="$width" height="$height" image-rendering="pixelated" href="data:image/png;base64,$base64Png" />
            </svg>
            """.trimIndent()
    }
}
