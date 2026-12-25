package com.video.decode

import android.util.Log
import java.nio.ByteBuffer

class MultiDeviceDecoder(
    private val uid: String,
    colorFormat: Int,
    codecType: Int,
    val enableSplit: Boolean = false
) {
    private val instanceKey = "$uid#${System.identityHashCode(this)}"
    companion object {
        const val COLOR_FORMAT_RGBA = 3 // C++ 端已改为 RGBA
        const val CODEC_H264 = 0
        const val CODEC_H265 = 1

        init {
            System.loadLibrary("multidevicedecoder")
        }
    }

    private var nativeHandle: Long = 0
    private var rgbFullBuffer: ByteBuffer? = null
    private var rgbTopBuffer: ByteBuffer? = null
    private var rgbBottomBuffer: ByteBuffer? = null
    private var fullW = -1; private var fullH = -1
    private var topW = -1;  private var topH = -1
    private var botW = -1;  private var botH = -1
    init {
//        nativeHandle = nativeInit(uid, colorFormat, codecType, enableSplit)
        nativeHandle = nativeInit(instanceKey, colorFormat, codecType, enableSplit)
        Log.d("MultiDeviceDecoder", "init nativeHandle=${nativeHandle} key=${instanceKey}")
        if (nativeHandle == 0L) {
            Log.d("MultiDeviceDecoder", "init nativeHandle=${nativeHandle} key=${instanceKey}")
            throw IllegalStateException("Failed to initialize native decoder for UID: $uid")
        }
    }

    fun decode(
        nalUnits: ByteBuffer, numBytes: Int, pts: Long,
        yuvFullArray: ByteArray? = null,
        yuvTopArray: ByteArray? = null,
        yuvBottomArray: ByteArray? = null
    ): Int {
        if (nativeHandle == 0L) return -1
        return nativeDecode(
            nativeHandle,
            nalUnits,
            numBytes,
            pts,
            yuvFullArray,
            yuvTopArray,
            yuvBottomArray
        )
    }

    fun getWidth(): Int = if (nativeHandle == 0L) 0 else nativeGetWidth(nativeHandle)
    fun getHeight(): Int = if (nativeHandle == 0L) 0 else nativeGetHeight(nativeHandle)

    fun getRgbFullBuffer(): ByteBuffer? {
        val w = getWidth(); val h = getHeight()
        if (w <= 0 || h <= 0) return null
        if (rgbFullBuffer == null || fullW != w || fullH != h) {
            rgbFullBuffer = nativeGetFullBuffer(nativeHandle)
            fullW = w; fullH = h
        }
        return rgbFullBuffer
    }

    fun getRgbTopBuffer(): ByteBuffer? {
        if (!enableSplit || nativeHandle == 0L) return null
        val w = getWidth(); val h = getHeight()
        if (w <= 0 || h <= 0) return null
        if (rgbTopBuffer == null || topW != w || topH != h) {
            rgbTopBuffer = nativeGetTopBuffer(nativeHandle)
            topW = w; topH = h
        }
        return rgbTopBuffer
    }

    fun getRgbBottomBuffer(): ByteBuffer? {
        if (!enableSplit || nativeHandle == 0L) return null
        val w = getWidth(); val h = getHeight()
        if (w <= 0 || h <= 0) return null
        if (rgbBottomBuffer == null || botW != w || botH != h) {
            rgbBottomBuffer = nativeGetBottomBuffer(nativeHandle)
            botW = w; botH = h
        }

//        if (enableSplit && rgbBottomBuffer == null && nativeHandle != 0L) {
//            rgbBottomBuffer = nativeGetBottomBuffer(nativeHandle)
//        }
        return rgbBottomBuffer
    }

    fun release() {
        if (nativeHandle != 0L) {
//            nativeDestroy(uid)
            nativeDestroy(instanceKey)
            nativeHandle = 0L
            rgbFullBuffer = null
            rgbTopBuffer = null
            rgbBottomBuffer = null
            botW = -1
            botH = -1
            topH = -1
            topW = -1
            fullW = -1
            fullH = -1
        }
    }

    private external fun nativeInit(
        uid: String,
        colorFormat: Int,
        codecType: Int,
        enableSplit: Boolean
    ): Long

    private external fun nativeDecode(
        handle: Long, nalUnits: ByteBuffer, numBytes: Int, pts: Long,
        yuvFullArray: ByteArray?, yuvTopArray: ByteArray?, yuvBottomArray: ByteArray?
    ): Int

    private external fun nativeGetWidth(handle: Long): Int
    private external fun nativeGetHeight(handle: Long): Int
    private external fun nativeGetFullBuffer(handle: Long): ByteBuffer?
    private external fun nativeGetTopBuffer(handle: Long): ByteBuffer?
    private external fun nativeGetBottomBuffer(handle: Long): ByteBuffer?
    private external fun nativeDestroy(uid: String)
}