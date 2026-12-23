package com.portavion.stickerboard

/**
 * JNI bridge to libwebp's `WebPAnimEncoder` for inter-frame animated WebP compression with
 * independent alpha quality, mixed lossy/lossless frame selection, and sharp YUV conversion.
 */
object NativeWebpAnim {
    /** True when the native `libstickerboard_webp.so` library loaded successfully. */
    val isAvailable: Boolean = try {
        System.loadLibrary("stickerboard_webp")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    /**
     * Encodes straight RGBA8 [frames] (`width * height * 4` bytes each) into an RFC 9649 animated
     * WebP byte array using `libwebp`'s `WebPAnimEncoder`, or returns null if native encoding is
     * unavailable or fails.
     */
    fun encodeRgbaFrames(
        frames: List<ByteArray>,
        width: Int,
        height: Int,
        frameDurationMs: Int,
        quality: Float,
        alphaQuality: Int,
        minimizeSize: Boolean,
        allowMixed: Boolean = true,
        useSharpYuv: Boolean = true,
        method: Int = 4,
    ): ByteArray? {
        if (!isAvailable || frames.isEmpty()) return null
        return nativeEncodeRgbaFrames(
            frames = frames.toTypedArray(),
            width = width,
            height = height,
            frameDurationMs = frameDurationMs,
            quality = quality,
            alphaQuality = alphaQuality,
            minimizeSize = minimizeSize,
            allowMixed = allowMixed,
            useSharpYuv = useSharpYuv,
            method = method,
        )
    }

    private external fun nativeEncodeRgbaFrames(
        frames: Array<ByteArray>,
        width: Int,
        height: Int,
        frameDurationMs: Int,
        quality: Float,
        alphaQuality: Int,
        minimizeSize: Boolean,
        allowMixed: Boolean,
        useSharpYuv: Boolean,
        method: Int,
    ): ByteArray?
}
