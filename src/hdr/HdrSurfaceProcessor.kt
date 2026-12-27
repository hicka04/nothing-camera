package dev.hicka04.nothingcamera.hdr

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executor

/**
 * カメラの映像に [HDR_FRAGMENT_SHADER] をかけて出力する [SurfaceProcessor]。
 *
 * OpenGL の処理はすべて専用スレッドで行う。CameraX からの呼び出しも [glExecutor] 経由で受け取ること。
 */
internal class HdrSurfaceProcessor : SurfaceProcessor {
    private val thread = HandlerThread("HdrSurfaceProcessor").apply { start() }
    private val handler = Handler(thread.looper)

    /** OpenGL の処理を行うスレッドで実行する [Executor]。 */
    val glExecutor = Executor { command -> handler.post(command) }

    // 以下の状態には glExecutor のスレッドからのみアクセスする
    private var renderer: HdrRenderer? = null
    private val inputs = mutableSetOf<SurfaceTexture>()
    private var currentInput: SurfaceTexture? = null
    private val outputs = mutableMapOf<SurfaceOutput, EGLSurface>()
    private var gain = 1f
    private var isReleased = false

    /** 暗部を持ち上げる倍率を設定する。1 のときは無変換になる。 */
    fun setGain(gain: Float) {
        glExecutor.execute { this.gain = gain }
    }

    /** 使用中の入出力がすべて閉じられた時点で、OpenGL のリソースとスレッドを解放する。 */
    fun release() {
        glExecutor.execute {
            isReleased = true
            releaseIfIdle()
        }
    }

    override fun onInputSurface(request: SurfaceRequest) {
        if (isReleased) {
            request.willNotProvideSurface()
            return
        }
        val renderer = obtainRenderer()
        val textureId = renderer.createTexture()
        val texture = SurfaceTexture(textureId).apply {
            setDefaultBufferSize(request.resolution.width, request.resolution.height)
        }
        val surface = Surface(texture)
        inputs += texture
        currentInput = texture

        request.provideSurface(surface, glExecutor) {
            texture.setOnFrameAvailableListener(null)
            inputs -= texture
            if (currentInput === texture) currentInput = null
            surface.release()
            texture.release()
            renderer.deleteTexture(textureId)
            releaseIfIdle()
        }
        texture.setOnFrameAvailableListener({ onFrameAvailable(it, textureId) }, handler)
    }

    override fun onOutputSurface(output: SurfaceOutput) {
        if (isReleased) {
            output.close()
            return
        }
        val renderer = obtainRenderer()
        val surface = output.getSurface(glExecutor) {
            outputs.remove(output)?.let(renderer::destroySurface)
            output.close()
            releaseIfIdle()
        }
        renderer.createSurface(surface)?.let { outputs[output] = it }
    }

    private fun onFrameAvailable(texture: SurfaceTexture, textureId: Int) {
        // 解放済みの入力に対する通知がキューに残っていた場合は無視する
        if (texture !in inputs) return
        val renderer = renderer ?: return
        renderer.makeCurrent()
        texture.updateTexImage()
        if (texture !== currentInput) return

        val inputMatrix = FloatArray(16).also(texture::getTransformMatrix)
        val outputMatrix = FloatArray(16)
        outputs.forEach { (output, eglSurface) ->
            output.updateTransformMatrix(outputMatrix, inputMatrix)
            renderer.draw(
                surface = eglSurface,
                width = output.size.width,
                height = output.size.height,
                textureId = textureId,
                textureMatrix = outputMatrix,
                gain = gain,
                timestampNanos = texture.timestamp,
            )
        }
    }

    private fun obtainRenderer(): HdrRenderer = renderer ?: HdrRenderer().also { renderer = it }

    private fun releaseIfIdle() {
        if (!isReleased || inputs.isNotEmpty() || outputs.isNotEmpty()) return
        renderer?.release()
        renderer = null
        thread.quitSafely()
    }
}

/** EGL と OpenGL ES 2.0 の呼び出しをまとめた描画処理。生成したスレッドからのみ使うこと。 */
private class HdrRenderer {
    private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: EGLContext

    /** 出力先がないときにコンテキストを有効にするための 1x1 のサーフェス。 */
    private val idleSurface: EGLSurface

    private val program: Int
    private val positionLocation: Int
    private val textureCoordLocation: Int
    private val textureMatrixLocation: Int
    private val gainLocation: Int

    init {
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }

        val configs = arrayOfNulls<EGLConfig>(1)
        val configCount = IntArray(1)
        val configAttributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        check(
            EGL14.eglChooseConfig(display, configAttributes, 0, configs, 0, 1, configCount, 0) &&
                configCount[0] > 0,
        ) { "eglChooseConfig failed" }
        config = checkNotNull(configs[0])

        context = EGL14.eglCreateContext(
            display,
            config,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0,
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        idleSurface = EGL14.eglCreatePbufferSurface(
            display,
            config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
            0,
        )
        makeCurrent()

        program = createProgram()
        positionLocation = GLES20.glGetAttribLocation(program, "aPosition")
        textureCoordLocation = GLES20.glGetAttribLocation(program, "aTextureCoord")
        textureMatrixLocation = GLES20.glGetUniformLocation(program, "uTextureMatrix")
        gainLocation = GLES20.glGetUniformLocation(program, "uGain")
    }

    fun makeCurrent() {
        check(EGL14.eglMakeCurrent(display, idleSurface, idleSurface, context)) { "eglMakeCurrent failed" }
    }

    fun createTexture(): Int {
        makeCurrent()
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        mapOf(
            GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_LINEAR,
            GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_LINEAR,
            GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE,
            GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE,
        ).forEach { (name, value) ->
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, name, value)
        }
        return ids[0]
    }

    fun deleteTexture(textureId: Int) {
        makeCurrent()
        GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
    }

    /** [surface] がすでに破棄されているなどで作れなかった場合は null を返す。 */
    fun createSurface(surface: Surface): EGLSurface? {
        val eglSurface = EGL14.eglCreateWindowSurface(
            display,
            config,
            surface,
            intArrayOf(EGL14.EGL_NONE),
            0,
        )
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            Log.w(TAG, "eglCreateWindowSurface failed: 0x${EGL14.eglGetError().toString(16)}")
            return null
        }
        return eglSurface
    }

    fun destroySurface(surface: EGLSurface) {
        makeCurrent()
        EGL14.eglDestroySurface(display, surface)
    }

    fun draw(
        surface: EGLSurface,
        width: Int,
        height: Int,
        textureId: Int,
        textureMatrix: FloatArray,
        gain: Float,
        timestampNanos: Long,
    ) {
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            // 出力先が閉じられる直前のフレームでは失敗することがあるため、描画だけを飛ばす
            Log.w(TAG, "eglMakeCurrent failed: 0x${EGL14.eglGetError().toString(16)}")
            return
        }
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniformMatrix4fv(textureMatrixLocation, 1, false, textureMatrix, 0)
        GLES20.glUniform1f(gainLocation, gain)
        GLES20.glEnableVertexAttribArray(positionLocation)
        GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 0, POSITIONS)
        GLES20.glEnableVertexAttribArray(textureCoordLocation)
        GLES20.glVertexAttribPointer(textureCoordLocation, 2, GLES20.GL_FLOAT, false, 0, TEXTURE_COORDS)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        EGLExt.eglPresentationTimeANDROID(display, surface, timestampNanos)
        if (!EGL14.eglSwapBuffers(display, surface)) {
            Log.w(TAG, "eglSwapBuffers failed: 0x${EGL14.eglGetError().toString(16)}")
        }
    }

    fun release() {
        makeCurrent()
        GLES20.glDeleteProgram(program)
        EGL14.eglMakeCurrent(
            display,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT,
        )
        EGL14.eglDestroySurface(display, idleSurface)
        EGL14.eglDestroyContext(display, context)
        // EGLDisplay は画面描画と共有されているため、eglTerminate は呼ばない
        EGL14.eglReleaseThread()
    }

    private fun createProgram(): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, HDR_VERTEX_SHADER)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, HDR_FRAGMENT_SHADER)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { GLES20.glGetProgramInfoLog(program) }
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source.trimStart())
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { GLES20.glGetShaderInfoLog(shader) }
        return shader
    }

    private companion object {
        const val TAG = "HdrRenderer"
        val POSITIONS = floatBufferOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val TEXTURE_COORDS = floatBufferOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

        fun floatBufferOf(vararg values: Float): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .put(values)
                .apply { position(0) }
    }
}
