package com.tutk.IOTC

import android.graphics.Bitmap
import java.io.OutputStream

/**
 * 轻量 GIF89a 编码器，不依赖第三方库。
 *
 * 采用 252 色固定调色板（6×7×6）＋标准 GIF LZW 压缩。监控画面以大面积纯色和低频细节为主，
 * 体积与观感都够用，单帧量化只需一次像素遍历，1080p 帧缩放后编码几十毫秒。
 *
 * 用法：
 * ```
 * val encoder = GifEncoder(delayMs = 100)
 * if (encoder.start(fos, width, height)) {
 *     frames.forEach { encoder.addFrame(it) }
 *     encoder.finish()
 * }
 * ```
 *
 * @param delayMs 每帧停留时间（毫秒），编码时换算成 GIF 的 1/100 秒
 * @param repeat  是否无限循环
 */
class GifEncoder(
    private val delayMs: Int = 100,
    private val repeat: Boolean = true
) {

    companion object {
        private val R_INDEX = IntArray(256) { it * 6 / 256 }
        private val G_INDEX = IntArray(256) { it * 7 / 256 }
        private val B_INDEX = IntArray(256) { it * 6 / 256 }

        /**252 色调色板（6×7×6 的笛卡尔积），剩余 4 项补黑，凑满 256 项全局色表*/
        private val PALETTE = ByteArray(256 * 3).also { table ->
            var i = 0
            for (r in 0 until 6) for (g in 0 until 7) for (b in 0 until 6) {
                table[i++] = (r * 255 / 5).toByte()
                table[i++] = (g * 255 / 6).toByte()
                table[i++] = (b * 255 / 5).toByte()
            }
            while (i < table.size) table[i++] = 0
        }
    }

    private var out: OutputStream? = null
    private var width = 0
    private var height = 0
    private var pixels: IntArray = IntArray(0)

    /**写文件头、全局色表、循环标记；返回 false 表示参数非法*/
    fun start(output: OutputStream, width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        out = output
        this.width = width
        this.height = height
        val os = output
        os.write("GIF89a".toByteArray())
        writeShort(os, width)
        writeShort(os, height)
        os.write(0xF7) // 有全局色表 + 8 位色深 + 256 项
        os.write(0)    // 背景色索引
        os.write(0)    // 像素宽高比
        os.write(PALETTE)
        if (repeat) {
            os.write(0x21); os.write(0xFF); os.write(0x0B)
            os.write("NETSCAPE2.0".toByteArray())
            os.write(0x03); os.write(0x01)
            writeShort(os, 0) // 0 表示无限循环
            os.write(0)
        }
        return true
    }

    /**追加一帧；尺寸与首帧不同时会自动缩放。返回 false 表示尚未 start*/
    fun addFrame(bitmap: Bitmap): Boolean {
        val os = out ?: return false
        if (width <= 0 || height <= 0) return false
        val src = if (bitmap.width == width && bitmap.height == height) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, width, height, true)
        }
        if (pixels.size != width * height) pixels = IntArray(width * height)
        src.getPixels(pixels, 0, width, 0, 0, width, height)
        if (src !== bitmap) src.recycle()

        val indices = ByteArray(width * height)
        for (i in pixels.indices) {
            val color = pixels[i]
            val r = (color shr 16) and 0xFF
            val g = (color shr 8) and 0xFF
            val b = color and 0xFF
            indices[i] = (R_INDEX[r] * 42 + G_INDEX[g] * 6 + B_INDEX[b]).toByte()
        }

        //图形控制扩展：disposal=1（保留上一帧），延迟，无透明色
        os.write(0x21); os.write(0xF9); os.write(0x04)
        os.write(0x04)
        writeShort(os, (delayMs / 10).coerceAtLeast(2))
        os.write(0)
        os.write(0)

        //图像描述符
        os.write(0x2C)
        writeShort(os, 0); writeShort(os, 0)
        writeShort(os, width); writeShort(os, height)
        os.write(0) // 无局部色表、非交错

        os.write(8) // LZW 最小码长
        writeLzw(os, indices)
        return true
    }

    /**写完文件结束符，必须调用，否则 GIF 不完整*/
    fun finish() {
        val os = out ?: return
        os.write(0x3B)
        os.flush()
        out = null
    }

    private fun writeShort(os: OutputStream, value: Int) {
        os.write(value and 0xFF)
        os.write((value shr 8) and 0xFF)
    }

    /**标准 GIF LZW：字典 code 从 258 起分配，达到 4096 时发 clear code 重建字典*/
    private fun writeLzw(os: OutputStream, indices: ByteArray) {
        val initCodeSize = 8
        val clearCode = 1 shl initCodeSize
        val eofCode = clearCode + 1
        var codeSize = initCodeSize + 1
        var nextCode = eofCode + 1
        var dict = HashMap<Int, Int>(4096)
        val writer = BlockWriter(os)

        writer.writeCode(clearCode, codeSize)
        var prefix = -1
        for (element in indices) {
            val pixel = element.toInt() and 0xFF
            if (prefix < 0) {
                prefix = pixel
                continue
            }
            val key = (prefix shl 8) or pixel
            val code = dict[key]
            if (code != null) {
                prefix = code
                continue
            }
            writer.writeCode(prefix, codeSize)
            //与标准 compress 一致：写完码、分配新条目前判断是否提升码长（解码器在同一时刻提升）
            if (nextCode > (1 shl codeSize) - 1 && codeSize < 12) codeSize++
            if (nextCode < 4096) {
                dict[key] = nextCode++
            } else {
                writer.writeCode(clearCode, codeSize)
                dict = HashMap(4096)
                codeSize = initCodeSize + 1
                nextCode = eofCode + 1
            }
            prefix = pixel
        }
        if (prefix >= 0) writer.writeCode(prefix, codeSize)
        writer.writeCode(eofCode, codeSize)
        writer.flush()
    }

    /**GIF 图像数据必须切成 ≤255 字节的子块，位序为 LSB first*/
    private class BlockWriter(private val os: OutputStream) {
        private var acc = 0
        private var bitCount = 0
        private val block = ByteArray(255)
        private var blockSize = 0

        fun writeCode(code: Int, codeSize: Int) {
            acc = acc or (code shl bitCount)
            bitCount += codeSize
            while (bitCount >= 8) {
                writeByte(acc and 0xFF)
                acc = acc shr 8
                bitCount -= 8
            }
        }

        private fun writeByte(value: Int) {
            block[blockSize++] = value.toByte()
            if (blockSize == 255) flushBlock()
        }

        private fun flushBlock() {
            if (blockSize == 0) return
            os.write(blockSize)
            os.write(block, 0, blockSize)
            blockSize = 0
        }

        fun flush() {
            if (bitCount > 0) {
                writeByte(acc and 0xFF)
                acc = 0
                bitCount = 0
            }
            flushBlock()
            os.write(0) // 子块结束符
        }
    }
}
