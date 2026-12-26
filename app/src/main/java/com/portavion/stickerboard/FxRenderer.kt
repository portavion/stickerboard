package com.portavion.stickerboard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.TextureView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/**
 * Pads [source] into a square `[size] x [size]` transparent bitmap using [fx]'s effect-specific
 * safe margins so outer effects never clip while tight-silhouette effects preserve maximum subject
 * resolution.
 */
internal fun padStickerForFx(
    source: Bitmap,
    size: Int,
    fx: StickerFx = StickerFx.Hellfire,
): Bitmap {
    val maxW = size * fx.padMaxW
    val maxH = size * fx.padMaxH
    val scale = minOf(maxW / source.width, maxH / source.height)
    val dstW = (source.width * scale).roundToInt().coerceIn(1, size)
    val dstH = (source.height * scale).roundToInt().coerceIn(1, size)
    val left = ((size - dstW) * 0.5f).roundToInt()
    val top = ((size - dstH) * fx.padTopBias).roundToInt().coerceIn(0, size - dstH)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { out ->
        Canvas(out).drawBitmap(source, null, Rect(left, top, left + dstW, top + dstH), paint)
    }
}

/**
 * Offscreen OpenGL ES 3.00 renderer that bakes a [StickerFx] onto a sticker bitmap as straight
 * RGBA8 frames, ARGB int arrays, or [Bitmap]s.
 *
 * Call on a background thread (e.g. the keyboard's delivery executor) and [release] when shutting
 * down.
 */
class FxBaker {
    private var engine: GlFxEngine? = null

    /**
     * Renders [frameCount] evenly spaced straight RGBA8 frames (`size * size * 4` bytes each) of
     * [fx] applied to [source] at `[size] x [size]` directly from GL without intermediate [Bitmap]
     * premultiply/unpremultiply roundtrips. Returns null if EGL / GLES 3.0 initialization fails.
     */
    fun bakeRgbaFrames(
        source: Bitmap,
        fx: StickerFx,
        size: Int = STICKER_SIZE_PX,
        frameCount: Int = fx.frameCount,
    ): List<ByteArray>? {
        val count = frameCount.coerceAtLeast(1)
        return bakeRgbaAt(source, fx, size, List(count) { it.toFloat() / count.toFloat() })
    }

    /**
     * Renders the one [Bitmap] frame of [fx] at [loopT] (0 to 1 through the loop) applied to [source]
     * at `[size] x [size]`. Returns null if EGL / GLES 3.0 initialization fails on the device.
     */
    fun bakePreviewFrame(source: Bitmap, fx: StickerFx, size: Int, loopT: Float): Bitmap? {
        val raw = bakeRgbaAt(source, fx, size, listOf(loopT))?.single() ?: return null
        val argb = IntArray(size * size).also { rgbaBytesToArgbInts(raw, it) }
        return Bitmap.createBitmap(argb, size, size, Bitmap.Config.ARGB_8888)
    }

    private fun bakeRgbaAt(source: Bitmap, fx: StickerFx, size: Int, loopTs: List<Float>): List<ByteArray>? {
        val gl = ensureEngine(size) ?: return null
        if (!gl.makeCurrent()) return null
        val padded = padStickerForFx(source, size, fx)
        return try {
            gl.uploadSticker(padded, computeSdf = fx.needsSdf)
            val byteLen = size * size * 4
            val readBuf = ByteBuffer.allocateDirect(byteLen).order(ByteOrder.nativeOrder())
            val frames = ArrayList<ByteArray>(loopTs.size)
            for (loopT in loopTs) {
                gl.draw(
                    fx = fx,
                    loopT = loopT,
                    width = size,
                    height = size,
                    flipY = false,
                    clearRgb = null,
                )
                readBuf.position(0)
                GLES30.glReadPixels(0, 0, size, size, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readBuf)
                readBuf.position(0)
                val raw = ByteArray(byteLen)
                readBuf.get(raw)
                frames += raw
            }
            frames
        } catch (t: Throwable) {
            Log.e(TAG, "FX bake failed for ${fx.id}", t)
            null
        } finally {
            padded.recycle()
        }
    }

    /**
     * Renders [frameCount] evenly spaced ARGB frames of [fx] applied to [source] at
     * `[size] x [size]` without intermediate [Bitmap] allocations. Returns null if EGL / GLES 3.0
     * initialization fails on the device.
     */
    fun bakeArgbFrames(
        source: Bitmap,
        fx: StickerFx,
        size: Int = STICKER_SIZE_PX,
        frameCount: Int = fx.frameCount,
    ): List<IntArray>? =
        bakeRgbaFrames(source, fx, size, frameCount)?.map { raw ->
            IntArray(size * size).also { rgbaBytesToArgbInts(raw, it) }
        }

    /**
     * Renders [frameCount] evenly spaced [Bitmap] frames of [fx] applied to [source] at
     * `[size] x [size]`. Returns null if EGL / GLES 3.0 initialization fails on the device.
     */
    fun bakeFrames(
        source: Bitmap,
        fx: StickerFx,
        size: Int = STICKER_SIZE_PX,
        frameCount: Int = fx.frameCount,
    ): List<Bitmap>? =
        bakeArgbFrames(source, fx, size, frameCount)?.map { argb ->
            Bitmap.createBitmap(argb, size, size, Bitmap.Config.ARGB_8888)
        }

    /** Releases the underlying EGL context and GPU textures. */
    fun release() {
        engine?.release()
        engine = null
    }

    private fun ensureEngine(size: Int): GlFxEngine? {
        val existing = engine
        if (existing != null && existing.pbufferSize == size) return existing
        existing?.release()
        return GlFxEngine.createOffscreen(size)?.also { engine = it }
    }

    companion object {
        private const val TAG = "stickerboard-fx"
    }
}

/**
 * Single lightweight [TextureView] rendering a live 60fps OpenGL ES 3.00 preview of one sticker
 * with a selectable [StickerFx]. Safe inside an [android.inputmethodservice.InputMethodService]
 * window (avoids [android.view.SurfaceView] Z-order punch-through).
 */
class FxPreviewView(context: Context, private val backdropColor: Int) :
    TextureView(context), TextureView.SurfaceTextureListener {

    @Volatile private var currentFx: StickerFx = StickerFx.Hellfire
    @Volatile private var pendingSticker: Bitmap? = null
    @Volatile private var stickerDirty = false
    @Volatile private var running = false

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var engine: GlFxEngine? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var startUptimeMs = 0L

    init {
        isOpaque = true
        surfaceTextureListener = this
    }

    /** Updates the sticker bitmap rendered by the preview. */
    fun setSticker(bitmap: Bitmap) {
        if (pendingSticker === bitmap) return
        pendingSticker = bitmap
        stickerDirty = true
    }

    /** Switches the active shader effect immediately. */
    fun setFx(fx: StickerFx) {
        if (currentFx == fx) return
        val prev = currentFx
        currentFx = fx
        if (prev.padMaxW != fx.padMaxW ||
            prev.padMaxH != fx.padMaxH ||
            prev.padTopBias != fx.padTopBias ||
            (fx.needsSdf && !prev.needsSdf)
        ) {
            stickerDirty = true
        }
        startUptimeMs = SystemClock.uptimeMillis()
    }

    /** Stops the render loop and releases GPU resources if active. */
    fun stopPreview() {
        pendingSticker = null
        stopRenderThread()
    }

    private fun stopRenderThread() {
        running = false
        val h = handler
        val t = thread
        handler = null
        thread = null
        if (h != null && t != null) {
            h.removeCallbacksAndMessages(null)
            h.post {
                engine?.release()
                engine = null
                t.quitSafely()
            }
        }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
        startUptimeMs = SystemClock.uptimeMillis()
        running = true
        val t = HandlerThread("sb-fx-preview").apply { start() }
        val h = Handler(t.looper)
        thread = t
        handler = h
        h.post {
            val gl = GlFxEngine.createForWindow(surface)
            if (gl == null) {
                Log.w(TAG, "Unable to create GLES 3.0 preview surface")
                return@post
            }
            engine = gl
            stickerDirty = true
            scheduleNextFrame(h)
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        stopRenderThread()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    private fun scheduleNextFrame(h: Handler) {
        if (!running) return
        val gl = engine ?: return
        if (!gl.makeCurrent()) return
        val fx = currentFx
        if (stickerDirty) {
            val src = pendingSticker
            if (src != null) {
                stickerDirty = false
                val padded = padStickerForFx(src, PREVIEW_TEX_SIZE, fx)
                try {
                    gl.uploadSticker(padded, computeSdf = fx.needsSdf)
                } finally {
                    padded.recycle()
                }
            }
        }
        val loopMs = if (fx.loopMs > 0) fx.loopMs else 2400
        val elapsed = (SystemClock.uptimeMillis() - startUptimeMs).coerceAtLeast(0L)
        val loopT = (elapsed % loopMs).toFloat() / loopMs.toFloat()
        gl.draw(
            fx = fx,
            loopT = loopT,
            width = surfaceWidth.coerceAtLeast(1),
            height = surfaceHeight.coerceAtLeast(1),
            flipY = true,
            clearRgb = backdropColor,
        )
        gl.swapBuffers()
        if (running) {
            h.postDelayed({ scheduleNextFrame(h) }, FRAME_INTERVAL_MS)
        }
    }

    companion object {
        private const val TAG = "stickerboard-fx"
        private const val PREVIEW_TEX_SIZE = 512
        private const val FRAME_INTERVAL_MS = 16L
    }
}

private class GlFxEngine private constructor(
    private val display: EGLDisplay,
    private val context: EGLContext,
    private val surface: EGLSurface,
    val pbufferSize: Int,
) {
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }
    private val programs = HashMap<StickerFx, FxProgram>()
    private var vertexShader = 0
    private var stickerTex = 0
    private var sdfTex = 0
    private var hasSticker = false
    private var hasSdf = false

    init {
        if (makeCurrent()) {
            vertexShader = compileShader(GLES30.GL_VERTEX_SHADER, FX_VERTEX_SHADER)
            val ids = IntArray(2)
            GLES30.glGenTextures(2, ids, 0)
            stickerTex = ids[0]
            sdfTex = ids[1]
            for (tex in ids) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            }
        }
    }

    fun makeCurrent(): Boolean =
        EGL14.eglMakeCurrent(display, surface, surface, context)

    fun swapBuffers() {
        EGL14.eglSwapBuffers(display, surface)
    }

    fun uploadSticker(padded: Bitmap, computeSdf: Boolean) {
        val w = padded.width
        val h = padded.height
        val argb = IntArray(w * h)
        padded.getPixels(argb, 0, w, 0, 0, w, h)
        val rgba = argbIntsToPremulRgbaBytes(argb)
        val texBuf = ByteBuffer.allocateDirect(rgba.size).order(ByteOrder.nativeOrder()).apply {
            put(rgba)
            position(0)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, stickerTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, texBuf,
        )
        hasSticker = true

        if (computeSdf) {
            val sdfW = minOf(w, 256)
            val sdfH = minOf(h, 256)
            val sdfArgb = if (sdfW == w && sdfH == h) {
                argb
            } else {
                val scaled = Bitmap.createScaledBitmap(padded, sdfW, sdfH, true)
                try {
                    IntArray(sdfW * sdfH).also { scaled.getPixels(it, 0, sdfW, 0, 0, sdfW, sdfH) }
                } finally {
                    if (scaled !== padded) scaled.recycle()
                }
            }
            val sdfBytes = buildFxSdfRgba(sdfArgb, sdfW, sdfH)
            val sdfBuf = ByteBuffer.allocateDirect(sdfBytes.size).order(ByteOrder.nativeOrder()).apply {
                put(sdfBytes)
                position(0)
            }
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sdfTex)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, sdfW, sdfH, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, sdfBuf,
            )
            hasSdf = true
        } else if (!hasSdf) {
            val empty = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).apply {
                put(byteArrayOf(255.toByte(), 0, 0, 0))
                position(0)
            }
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sdfTex)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 1, 1, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, empty,
            )
            hasSdf = true
        }
    }

    fun draw(
        fx: StickerFx,
        loopT: Float,
        width: Int,
        height: Int,
        flipY: Boolean,
        clearRgb: Int?,
    ) {
        GLES30.glViewport(0, 0, width, height)
        if (clearRgb != null) {
            GLES30.glClearColor(
                ((clearRgb ushr 16) and 0xFF) / 255f,
                ((clearRgb ushr 8) and 0xFF) / 255f,
                (clearRgb and 0xFF) / 255f,
                1f,
            )
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        } else {
            GLES30.glClearColor(0f, 0f, 0f, 0f)
            GLES30.glDisable(GLES30.GL_BLEND)
        }
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (!hasSticker) return

        val p = programFor(fx) ?: return
        GLES30.glUseProgram(p.program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, stickerTex)
        GLES30.glUniform1i(p.uTex, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sdfTex)
        GLES30.glUniform1i(p.uSdf, 1)

        GLES30.glUniform1f(p.uFlipY, if (flipY) 1f else 0f)
        GLES30.glUniform1f(p.uLoopT, loopT)
        GLES30.glUniform1f(p.uIntensity, 1.04f)
        GLES30.glUniform1f(p.uScale, 1.0f)
        GLES30.glUniform3f(
            p.uColorA,
            ((fx.colorA ushr 16) and 0xFF) / 255f,
            ((fx.colorA ushr 8) and 0xFF) / 255f,
            (fx.colorA and 0xFF) / 255f,
        )
        GLES30.glUniform3f(
            p.uColorB,
            ((fx.colorB ushr 16) and 0xFF) / 255f,
            ((fx.colorB ushr 8) and 0xFF) / 255f,
            (fx.colorB and 0xFF) / 255f,
        )

        quad.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quad)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
    }

    fun release() {
        if (makeCurrent()) {
            for (p in programs.values) GLES30.glDeleteProgram(p.program)
            programs.clear()
            if (vertexShader != 0) GLES30.glDeleteShader(vertexShader)
            if (stickerTex != 0 || sdfTex != 0) {
                GLES30.glDeleteTextures(2, intArrayOf(stickerTex, sdfTex), 0)
            }
        }
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, surface)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
    }

    private fun programFor(fx: StickerFx): FxProgram? {
        programs[fx]?.let { return it }
        if (vertexShader == 0) return null
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fx.fragmentShader())
        if (fs == 0) return null
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vertexShader)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(fs)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Program link failed for ${fx.id}: ${GLES30.glGetProgramInfoLog(prog)}")
            GLES30.glDeleteProgram(prog)
            return null
        }
        return FxProgram(
            program = prog,
            uTex = GLES30.glGetUniformLocation(prog, "uTex"),
            uSdf = GLES30.glGetUniformLocation(prog, "uSdf"),
            uFlipY = GLES30.glGetUniformLocation(prog, "uFlipY"),
            uLoopT = GLES30.glGetUniformLocation(prog, "uLoopT"),
            uIntensity = GLES30.glGetUniformLocation(prog, "uIntensity"),
            uScale = GLES30.glGetUniformLocation(prog, "uScale"),
            uColorA = GLES30.glGetUniformLocation(prog, "uColorA"),
            uColorB = GLES30.glGetUniformLocation(prog, "uColorB"),
        ).also { programs[fx] = it }
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Shader compile failed: ${GLES30.glGetShaderInfoLog(shader)}")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private data class FxProgram(
        val program: Int,
        val uTex: Int,
        val uSdf: Int,
        val uFlipY: Int,
        val uLoopT: Int,
        val uIntensity: Int,
        val uScale: Int,
        val uColorA: Int,
        val uColorB: Int,
    )

    companion object {
        private const val TAG = "stickerboard-fx"

        fun createOffscreen(size: Int): GlFxEngine? =
            create(surfaceType = EGL14.EGL_PBUFFER_BIT, pbufferSize = size, window = null)

        fun createForWindow(surfaceTexture: SurfaceTexture): GlFxEngine? =
            create(surfaceType = EGL14.EGL_WINDOW_BIT, pbufferSize = 0, window = surfaceTexture)

        private fun create(surfaceType: Int, pbufferSize: Int, window: SurfaceTexture?): GlFxEngine? {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return null
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return null
            val config = chooseEglConfig(display, surfaceType, 0x0040)
                ?: chooseEglConfig(display, surfaceType, EGL14.EGL_OPENGL_ES2_BIT)
            if (config == null) {
                EGL14.eglTerminate(display)
                return null
            }
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (context == EGL14.EGL_NO_CONTEXT) {
                EGL14.eglTerminate(display)
                return null
            }
            val surface = if (window != null) {
                EGL14.eglCreateWindowSurface(display, config, window, intArrayOf(EGL14.EGL_NONE), 0)
            } else {
                val pbufAttribs = intArrayOf(
                    EGL14.EGL_WIDTH, pbufferSize,
                    EGL14.EGL_HEIGHT, pbufferSize,
                    EGL14.EGL_NONE,
                )
                EGL14.eglCreatePbufferSurface(display, config, pbufAttribs, 0)
            }
            if (surface == EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
                return null
            }
            return GlFxEngine(display, context, surface, pbufferSize)
        }
        private fun chooseEglConfig(display: EGLDisplay, surfaceType: Int, renderableType: Int): EGLConfig? {
            val cfgAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, renderableType,
                EGL14.EGL_SURFACE_TYPE, surfaceType,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            return if (EGL14.eglChooseConfig(display, cfgAttribs, 0, configs, 0, 1, num, 0) && num[0] > 0) {
                configs[0]
            } else {
                null
            }
        }
    }
}

private fun argbIntsToPremulRgbaBytes(argb: IntArray): ByteArray {
    val out = ByteArray(argb.size * 4)
    for (i in argb.indices) {
        val c = argb[i]
        val a = (c ushr 24) and 0xFF
        val o = i * 4
        if (a == 0) {
            out[o] = 0
            out[o + 1] = 0
            out[o + 2] = 0
            out[o + 3] = 0
        } else if (a == 255) {
            out[o] = ((c ushr 16) and 0xFF).toByte()
            out[o + 1] = ((c ushr 8) and 0xFF).toByte()
            out[o + 2] = (c and 0xFF).toByte()
            out[o + 3] = 255.toByte()
        } else {
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            out[o] = ((r * a + 127) / 255).toByte()
            out[o + 1] = ((g * a + 127) / 255).toByte()
            out[o + 2] = ((b * a + 127) / 255).toByte()
            out[o + 3] = a.toByte()
        }
    }
    return out
}

private fun rgbaBytesToArgbInts(rgba: ByteArray, dst: IntArray) {
    for (i in dst.indices) {
        val o = i * 4
        val r = rgba[o].toInt() and 0xFF
        val g = rgba[o + 1].toInt() and 0xFF
        val b = rgba[o + 2].toInt() and 0xFF
        val a = rgba[o + 3].toInt() and 0xFF
        dst[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
    }
}
