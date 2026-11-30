package com.example.render

import android.graphics.Bitmap
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix as GlMatrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import com.example.data.model.PageItem
import com.example.data.repository.WallpaperRepository
import com.example.diagnostics.WallpaperDiagnosticsRecorder
import com.example.transition.TransitionRegistry
import com.example.util.ImageProcessingUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.sin

class GpuWallpaperRenderer(
    private val repository: WallpaperRepository
) : WallpaperRenderBackend {
    private data class PendingFrame(
        val request: GpuFrameRequest,
        val onSubmitted: (GpuFrameRequest) -> Unit,
        val onFailure: () -> Unit,
        val onRetryNeeded: () -> Unit
    )

    private data class AssetKey(
        val generation: Long,
        val darkenedGeneration: Long,
        val page: PageItem?,
        val pageIndex: Int,
        val width: Int,
        val height: Int,
        val usesParallax: Boolean,
        val darkened: Boolean
    )

    private data class AssetSlot(
        val pageIndex: Int,
        val usesParallax: Boolean,
        val darkened: Boolean
    )

    private data class PageRenderTextures(
        val primary: PageTexture?,
        val darkBlendTarget: PageTexture? = null,
        val darkMix: Float = 0f
    )

    private inner class PageTexture(
        val key: AssetKey,
        val textureId: Int,
        val blurredTextureId: Int,
        val originalWidth: Int,
        val originalHeight: Int,
        val leftTravelPx: Int,
        val rightTravelPx: Int
    ) {
        fun delete() {
            glDeleteTextures(textureId, blurredTextureId)
        }
    }

    private data class MissingAsset(val key: AssetKey, val retryAfterNanos: Long)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val renderThread = HandlerThread("PagedWallpaperGL").apply { start() }
    private val renderHandler = Handler(renderThread.looper)
    private val frameLock = Any()
    private var renderScheduled = false
    private var pendingFrame: PendingFrame? = null

    @Volatile
    private var windowSurface: Surface? = null

    @Volatile
    private var surfaceWidth = 0

    @Volatile
    private var surfaceHeight = 0

    @Volatile
    private var released = false

    private var eglDisplay: EGLDisplay? = null
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext? = null
    private var eglSurface: EGLSurface? = null
    private var boundWindowSurface: Surface? = null
    private var consecutiveGlFailures = 0
    private var missingConfiguredTextureInFrame = false
    private var textureProgram = 0
    private var blurProgram = 0
    private var whiteTexture = 0
    private var debugCardTexture = 0
    private var debugCircleTexture = 0
    private var debugTextureDensity = 0f
    private var signalCardTexture = 0
    private var signalCardLines: List<String> = emptyList()
    private var signalCardDensity = 0f
    private var signalCardWidthPx = 0
    private var signalCardHeightPx = 0
    private var maxTextureSize = 0
    private var scheduledPrewarmKey: String? = null
    private var prewarmPageIndices: List<Int> = emptyList()
    private var prewarmPageCursor = 0
    private var prewarmStartedAtNanos = 0L
    private var motionBlurTexture = 0
    private var motionBlurFramebuffer = 0
    private var motionBlurWidth = 0
    private var motionBlurHeight = 0

    private val pageTextures = mutableMapOf<AssetSlot, PageTexture>()
    private val missingAssets = mutableMapOf<AssetSlot, MissingAsset>()

    private val baseProjectionMatrix = FloatArray(16)
    private val sceneScaleMatrix = FloatArray(16)
    private val projectionMatrix = FloatArray(16)
    private val modelMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val cubeMatrix = FloatArray(16)
    private val cubeScaleMatrix = FloatArray(16)
    private val graphicsMatrixValues = FloatArray(9)
    private val cubeCamera = Camera()
    private val graphicsMatrix = android.graphics.Matrix()

    private val quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    0f, 0f, 0f, 0f,
                    1f, 0f, 1f, 0f,
                    0f, 1f, 0f, 1f,
                    1f, 1f, 1f, 1f
                )
            )
            position(0)
        }

    override fun onSurfaceChanged(surface: Surface, width: Int, height: Int) {
        if (released || width <= 0 || height <= 0) return
        val sizeChanged = surfaceWidth != width || surfaceHeight != height
        windowSurface = surface
        surfaceWidth = width
        surfaceHeight = height
        renderHandler.post {
            if (released) return@post
            if (sizeChanged) {
                scheduledPrewarmKey = null
                prewarmPageIndices = emptyList()
                prewarmPageCursor = 0
                releasePageTextures()
                releaseMotionBlurTarget()
            }
        }
    }

    override fun onSurfaceDestroyed() {
        windowSurface = null
        scheduledPrewarmKey = null
        prewarmPageIndices = emptyList()
        prewarmPageCursor = 0
        synchronized(frameLock) { pendingFrame = null }
        renderHandler.post { detachWindowSurface() }
    }

    override fun render(
        request: GpuFrameRequest,
        onSubmitted: (GpuFrameRequest) -> Unit,
        onFailure: () -> Unit,
        onRetryNeeded: () -> Unit
    ) {
        if (released) return
        val shouldSchedule = synchronized(frameLock) {
            pendingFrame = PendingFrame(request, onSubmitted, onFailure, onRetryNeeded)
            if (renderScheduled) {
                false
            } else {
                renderScheduled = true
                true
            }
        }
        if (shouldSchedule) renderHandler.post { drainFrame() }
    }

    override fun release() {
        if (released) return
        released = true
        windowSurface = null
        synchronized(frameLock) { pendingFrame = null }
        renderHandler.post {
            destroyGl()
            renderThread.quitSafely()
        }
    }

    private fun drainFrame() {
        val frame = synchronized(frameLock) {
            val next = pendingFrame
            pendingFrame = null
            renderScheduled = false
            next
        }
        if (frame == null || released) return
        val surface = windowSurface ?: return
        if (!surface.isValid) return
        try {
            ensureGlReady(surface, frame.request.width, frame.request.height)
            missingConfiguredTextureInFrame = false
            drawFrame(frame.request)
            val display = eglDisplay ?: throw IllegalStateException("EGL display is unavailable")
            val drawSurface = eglSurface ?: throw IllegalStateException("EGL surface is unavailable")
            if (!EGL14.eglSwapBuffers(display, drawSurface)) {
                throw IllegalStateException("eglSwapBuffers failed: 0x${EGL14.eglGetError().toString(16)}")
            }
            consecutiveGlFailures = 0
            schedulePageTexturePrewarm(frame)
            val needsAssetRetry = missingConfiguredTextureInFrame
            mainHandler.post {
                if (!released) frame.onSubmitted(frame.request)
            }
            if (needsAssetRetry) {
                mainHandler.postDelayed({
                    if (!released && windowSurface?.isValid == true) {
                        frame.onRetryNeeded()
                    }
                }, ASSET_RETRY_DELAY_MS)
            }
        } catch (error: Throwable) {
            Log.e(TAG, "GPU wallpaper rendering error; resetting GL state", error)
            destroyGl()
            if (!surface.isValid || released) return
            consecutiveGlFailures++
            if (consecutiveGlFailures >= MAX_CONSECUTIVE_GL_FAILURES) {
                mainHandler.post {
                    if (!released && windowSurface != null) frame.onFailure()
                }
            } else {
                mainHandler.postDelayed({
                    if (!released && windowSurface?.isValid == true) {
                        frame.onRetryNeeded()
                    }
                }, TRANSIENT_RETRY_DELAY_MS)
            }
        }
    }

    private fun schedulePageTexturePrewarm(pending: PendingFrame) {
        val frame = pending.request
        val key = listOf(
            frame.width,
            frame.height,
            repository.bitmapGeneration,
            repository.darkenedBitmapGeneration,
            frame.state.pages.hashCode(),
            frame.state.transitions.hashCode(),
            frame.state.darken.hashCode()
        ).joinToString(":")
        if (scheduledPrewarmKey == key) return
        scheduledPrewarmKey = key
        prewarmPageIndices = frame.state.pages.map { it.pageIndex }.distinct().sorted()
        prewarmPageCursor = 0
        prewarmStartedAtNanos = System.nanoTime()
        renderHandler.postDelayed(
            { runPageTexturePrewarm(pending, key) },
            PAGE_TEXTURE_PREWARM_DELAY_MS
        )
    }

    private fun runPageTexturePrewarm(pending: PendingFrame, key: String) {
        if (released || scheduledPrewarmKey != key || eglContext == null) return
        val hasPendingFrame = synchronized(frameLock) { pendingFrame != null }
        if (hasPendingFrame) {
            renderHandler.postDelayed(
                { runPageTexturePrewarm(pending, key) },
                PAGE_TEXTURE_PREWARM_RETRY_MS
            )
            return
        }

        val pageIndex = prewarmPageIndices.getOrNull(prewarmPageCursor)
        if (pageIndex != null) {
            try {
                prewarmConfiguredPage(pending.request, pageIndex)
            } catch (error: Throwable) {
                Log.e(TAG, "Failed to prewarm page $pageIndex", error)
            }
            prewarmPageCursor++
        }
        if (prewarmPageCursor < prewarmPageIndices.size) {
            // Yield between pages so a newly requested wallpaper frame can take priority.
            renderHandler.postDelayed(
                { runPageTexturePrewarm(pending, key) },
                PAGE_TEXTURE_PREWARM_STEP_DELAY_MS
            )
            return
        }

        val elapsedMs = (System.nanoTime() - prewarmStartedAtNanos) / 1_000_000.0
        Log.i(TAG, "Page texture prewarm completed in %.2f ms".format(elapsedMs))
        mainHandler.post {
            if (!released && windowSurface?.isValid == true) pending.onRetryNeeded()
        }
    }

    private fun prewarmConfiguredPage(frame: GpuFrameRequest, pageIndex: Int) {
        val page = frame.state.pages.find { it.pageIndex == pageIndex } ?: return
        if (page.isBlank || (page.originalId == null && page.croppedFileName == null)) return

        val prewarmDarkened = frame.state.darken.isEnabled &&
            repository.shouldDarkenPage(page, frame.state.darken)
        for (usesParallax in listOf(false, true)) {
            getPageTexture(frame, pageIndex, usesParallax, darkened = false, isPrewarm = true)
            if (prewarmDarkened) {
                getPageTexture(frame, pageIndex, usesParallax, darkened = true, isPrewarm = true)
            }
        }
    }

    private fun ensureGlReady(surface: Surface, width: Int, height: Int) {
        if (eglDisplay == null) {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) throw IllegalStateException("No EGL display")
            val versions = IntArray(2)
            if (!EGL14.eglInitialize(display, versions, 0, versions, 1)) {
                throw IllegalStateException("eglInitialize failed")
            }
            eglDisplay = display

            val attributes = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 0,
                EGL14.EGL_STENCIL_SIZE, 0,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val counts = IntArray(1)
            if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, counts, 0) ||
                counts[0] <= 0
            ) {
                throw IllegalStateException("No OpenGL ES 2.0 configuration")
            }
            val chosenConfig = configs[0] ?: throw IllegalStateException("Missing EGL config")
            eglConfig = chosenConfig
            val context = EGL14.eglCreateContext(
                display,
                chosenConfig,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                0
            )
            if (context == null || context == EGL14.EGL_NO_CONTEXT) {
                throw IllegalStateException("eglCreateContext failed")
            }
            eglContext = context

            val window = EGL14.eglCreateWindowSurface(
                display,
                chosenConfig,
                surface,
                intArrayOf(EGL14.EGL_NONE),
                0
            )
            if (window == null || window == EGL14.EGL_NO_SURFACE) {
                throw IllegalStateException("eglCreateWindowSurface failed")
            }
            eglSurface = window
            boundWindowSurface = surface
            if (!EGL14.eglMakeCurrent(display, window, window, context)) {
                throw IllegalStateException("eglMakeCurrent failed")
            }
            EGL14.eglSwapInterval(display, 1)
            initializeGlResources()
        } else if (surface !== boundWindowSurface || eglSurface == null) {
            val display = requireNotNull(eglDisplay)
            val context = requireNotNull(eglContext)
            val config = eglConfig ?: throw IllegalStateException("EGL config unavailable")
            EGL14.eglMakeCurrent(
                display,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            eglSurface?.let { EGL14.eglDestroySurface(display, it) }
            eglSurface = null
            boundWindowSurface = null
            val window = EGL14.eglCreateWindowSurface(
                display,
                config,
                surface,
                intArrayOf(EGL14.EGL_NONE),
                0
            )
            if (window == null || window == EGL14.EGL_NO_SURFACE) {
                throw IllegalStateException("eglCreateWindowSurface failed on surface rebind")
            }
            eglSurface = window
            boundWindowSurface = surface
            if (!EGL14.eglMakeCurrent(display, window, window, context)) {
                throw IllegalStateException("eglMakeCurrent failed on surface rebind")
            }
            EGL14.eglSwapInterval(display, 1)
        }
        if (eglSurface == null) throw IllegalStateException("EGL surface was not created")
        GlMatrix.orthoM(
            baseProjectionMatrix,
            0,
            0f,
            width.toFloat(),
            height.toFloat(),
            0f,
            -1000f,
            1000f
        )
        System.arraycopy(baseProjectionMatrix, 0, projectionMatrix, 0, 16)
        GLES20.glViewport(0, 0, width, height)
    }

    private fun initializeGlResources() {
        textureProgram = createProgram(TEXTURE_VERTEX_SHADER, TEXTURE_FRAGMENT_SHADER)
        blurProgram = createProgram(TEXTURE_VERTEX_SHADER, BLUR_FRAGMENT_SHADER)
        whiteTexture = createSolidTexture()
        val sizes = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, sizes, 0)
        maxTextureSize = sizes[0].coerceAtLeast(1)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    }

    private fun drawFrame(frame: GpuFrameRequest) {
        if (frame.motionBlurRadius > 0 && frame.motionBlurDirection != 0) {
            ensureMotionBlurTarget(frame.width, frame.height)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, motionBlurFramebuffer)
            GLES20.glViewport(0, 0, motionBlurWidth, motionBlurHeight)
            renderWallpaper(frame = frame)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, frame.width, frame.height)
            drawMotionBlur(frame)
            GLES20.glEnable(GLES20.GL_BLEND)
        } else {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, frame.width, frame.height)
            renderWallpaper(frame = frame)
        }
        if (frame.entryBlackFadeAlpha > 0.004f) {
            drawRect(
                0f,
                0f,
                frame.width.toFloat(),
                frame.height.toFloat(),
                0f,
                0f,
                0f,
                frame.entryBlackFadeAlpha.coerceIn(0f, 1f)
            )
        }
        drawDebugIndicators(frame)
    }

    private fun renderWallpaper(frame: GpuFrameRequest) {
        val entryScale = frame.entryScale.coerceIn(1f, 2f)
        val isZoomedEntry = entryScale > 1.0005f
        GLES20.glClearColor(18f / 255f, 22f / 255f, 34f / 255f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val setting = frame.state.transitions.getOrNull(frame.pageA)
        val transitionId = setting?.transitionId(frame.swipeForward) ?: frame.state.transitionType
        val transition = TransitionRegistry.get(transitionId)
        val isEdgeOverScroll = frame.pageA == frame.pageB &&
            kotlin.math.abs(frame.edgeOverScrollFraction) > EdgeOverScrollController.FRACTION_EPSILON
        val pageCount = frame.state.calibration.pageCount.coerceAtLeast(1)

        if (isZoomedEntry) {
            GlMatrix.setIdentityM(sceneScaleMatrix, 0)
            GlMatrix.translateM(sceneScaleMatrix, 0, frame.width / 2f, frame.height / 2f, 0f)
            GlMatrix.scaleM(sceneScaleMatrix, 0, entryScale, entryScale, 1f)
            GlMatrix.translateM(sceneScaleMatrix, 0, -frame.width / 2f, -frame.height / 2f, 0f)
            GlMatrix.multiplyMM(projectionMatrix, 0, baseProjectionMatrix, 0, sceneScaleMatrix, 0)
        } else {
            System.arraycopy(baseProjectionMatrix, 0, projectionMatrix, 0, 16)
        }

        try {
            if (isEdgeOverScroll) {
                val edgePage = resolvePageTextures(frame, frame.pageA, usesParallax = true)
                drawEdgeOverScroll(frame, edgePage)
            } else {
                val hasLeftEdgeResidual = frame.pageA == 0 &&
                    frame.edgeOverScrollFraction < -EdgeOverScrollController.FRACTION_EPSILON
                val lastPageIndex = (pageCount - 1).coerceAtLeast(0)
                val hasRightEdgeResidual = frame.pageB == lastPageIndex &&
                    frame.edgeOverScrollFraction > EdgeOverScrollController.FRACTION_EPSILON
                val pageATex = resolvePageTextures(
                    frame,
                    frame.pageA,
                    transition.supportsParallax || hasLeftEdgeResidual
                )
                val pageBTex = if (frame.pageA == frame.pageB) {
                    PageRenderTextures(primary = null)
                } else {
                    resolvePageTextures(
                        frame,
                        frame.pageB,
                        transition.supportsParallax || hasRightEdgeResidual
                    )
                }
                val pageA = pageATex.primary
                val pageB = pageBTex.primary
                val pageAEdgeResidualPx = if (hasLeftEdgeResidual && pageA != null && pageA.leftTravelPx > 0) {
                    -EdgeOverScrollScaling.computeTravelPx(
                        absIntensity = -frame.edgeOverScrollFraction,
                        availableTravelPx = pageA.leftTravelPx,
                        screenWidth = frame.width
                    )
                } else {
                    0f
                }
                val pageBEdgeResidualPx = if (hasRightEdgeResidual && pageB != null && pageB.rightTravelPx > 0) {
                    EdgeOverScrollScaling.computeTravelPx(
                        absIntensity = frame.edgeOverScrollFraction,
                        availableTravelPx = pageB.rightTravelPx,
                        screenWidth = frame.width
                    )
                } else {
                    0f
                }
                val parallaxMotion = setting?.parallaxMotion(frame.swipeForward)
                val slowImageMotionEnabled = parallaxMotion?.slowImageMotionEnabled ?: false
                val parallaxOutgoingRate = parallaxMotion?.outgoingMotionRate?.coerceIn(0f, 1f) ?: 1f
                val parallaxIncomingRate = parallaxMotion?.incomingMotionRate?.coerceIn(0f, 1f) ?: 1f
                val revealRates = setting?.revealMotionRates(frame.swipeForward)
                val revealOutgoingRate = revealRates?.outgoingRate ?: 0f
                val revealIncomingRate = revealRates?.incomingRate ?: 0f

                when (transition.id) {
                    "parallax", "parallax_classic" -> drawParallax(
                        frame,
                        pageATex,
                        pageBTex,
                        transition.id == "parallax_classic",
                        slowImageMotionEnabled,
                        parallaxOutgoingRate,
                        parallaxIncomingRate,
                        pageAEdgeResidualPx,
                        pageBEdgeResidualPx
                    )
                    "swipe_reveal", "swipe_reveal_stacked" -> drawSwipeReveal(
                        frame,
                        pageATex,
                        pageBTex,
                        transition.id == "swipe_reveal",
                        revealOutgoingRate,
                        revealIncomingRate,
                        pageAEdgeResidualPx,
                        pageBEdgeResidualPx
                    )
                    "fade" -> drawFade(frame, pageATex, pageBTex)
                    "soft_blur" -> drawSoftBlur(frame, pageATex, pageBTex)
                    "depth" -> drawDepth(frame, pageATex, pageBTex)
                    "slide_over" -> drawSlideOver(
                        frame,
                        pageATex,
                        pageBTex,
                        pageAEdgeResidualPx,
                        pageBEdgeResidualPx
                    )
                    "cube" -> drawCube(frame, pageATex, pageBTex)
                    else -> drawScroll(frame, pageATex, pageBTex, pageAEdgeResidualPx, pageBEdgeResidualPx)
                }
            }
        } finally {
            System.arraycopy(baseProjectionMatrix, 0, projectionMatrix, 0, 16)
        }
    }

    private fun resolvePageTextures(
        frame: GpuFrameRequest,
        pageIndex: Int,
        usesParallax: Boolean
    ): PageRenderTextures {
        val page = frame.state.pages.find { it.pageIndex == pageIndex }
        val canDarken = repository.shouldDarkenPage(page, frame.state.darken)
        val effectiveMix = if (canDarken) frame.darkenMix.coerceIn(0f, 1f) else 0f
        if (effectiveMix <= 0.001f) {
            return PageRenderTextures(
                primary = getPageTexture(frame, pageIndex, usesParallax, darkened = false)
            )
        }
        if (effectiveMix >= 0.999f) {
            return PageRenderTextures(
                primary = getPageTexture(frame, pageIndex, usesParallax, darkened = true)
            )
        }
        val normal = getPageTexture(frame, pageIndex, usesParallax, darkened = false)
        val dark = getPageTexture(frame, pageIndex, usesParallax, darkened = true)
        return when {
            normal != null && dark != null -> PageRenderTextures(
                primary = normal,
                darkBlendTarget = dark,
                darkMix = effectiveMix
            )
            normal != null -> PageRenderTextures(primary = normal)
            else -> PageRenderTextures(primary = dark)
        }
    }

    private fun drawEdgeOverScroll(frame: GpuFrameRequest, pageTex: PageRenderTextures) {
        val page = pageTex.primary ?: return
        val sourceLeft = EdgeOverScrollScaling.computeSourceLeftPx(
            intensity = frame.edgeOverScrollFraction,
            leftTravelPx = page.leftTravelPx,
            rightTravelPx = page.rightTravelPx,
            screenWidth = frame.width
        )
        drawPage(pageTex, 0, sourceLeft, frame, 1f)
    }

    private fun drawScroll(
        frame: GpuFrameRequest,
        pageATex: PageRenderTextures,
        pageBTex: PageRenderTextures,
        pageAEdgeResidualPx: Float = 0f,
        pageBEdgeResidualPx: Float = 0f
    ) {
        val pageA = pageATex.primary
        val pageB = pageBTex.primary
        val p = frame.progress.coerceIn(0f, 1f)
        if (pageA != null && p < 1f) {
            val leftA = (-p * frame.width).toInt()
            if (pageAEdgeResidualPx != 0f && pageA.originalWidth > frame.width) {
                drawPage(pageATex, leftA, pageA.leftTravelPx + pageAEdgeResidualPx, frame, 1f)
            } else {
                drawFullPage(pageATex, leftA, frame, 1f)
            }
        }
        if (pageB != null && p > 0f) {
            val leftB = ((1f - p) * frame.width).toInt()
            if (pageBEdgeResidualPx != 0f && pageB.originalWidth > frame.width) {
                drawPage(pageBTex, leftB, pageB.leftTravelPx + pageBEdgeResidualPx, frame, 1f)
            } else {
                drawFullPage(pageBTex, leftB, frame, 1f)
            }
        }
    }

    private fun drawParallax(
        frame: GpuFrameRequest,
        pageATex: PageRenderTextures,
        pageBTex: PageRenderTextures,
        classicIncoming: Boolean,
        slowImageMotionEnabled: Boolean,
        outgoingMotionRate: Float,
        incomingMotionRate: Float,
        pageAEdgeResidualPx: Float = 0f,
        pageBEdgeResidualPx: Float = 0f
    ) {
        val pageA = pageATex.primary
        val pageB = pageBTex.primary
        val p = frame.progress.coerceIn(0f, 1f)
        val outgoingRate = outgoingMotionRate.coerceIn(0f, 1f)
        val incomingRate = incomingMotionRate.coerceIn(0f, 1f)
        val pageARate = if (frame.swipeForward) outgoingRate else incomingRate
        val pageBRate = if (frame.swipeForward) incomingRate else outgoingRate
        val sourceA = (
            if (slowImageMotionEnabled) {
                (pageA?.leftTravelPx ?: 0) * (1f - pageARate * p)
            } else {
                (pageA?.leftTravelPx ?: 0) + (pageA?.rightTravelPx ?: 0) * pageARate * p
            }
            ) + pageAEdgeResidualPx
        val sourceB = (
            if (slowImageMotionEnabled || classicIncoming) {
                (pageB?.leftTravelPx ?: 0) + (pageB?.rightTravelPx ?: 0) * pageBRate * (1f - p)
            } else {
                (pageB?.leftTravelPx ?: 0) * (1f - pageBRate * (1f - p))
            }
            ) + pageBEdgeResidualPx
        if (pageA != null) drawPage(pageATex, (-p * frame.width).toInt(), sourceA, frame, 1f)
        if (pageB != null) drawPage(pageBTex, ((1f - p) * frame.width).toInt(), sourceB, frame, 1f)
    }

    private fun drawSwipeReveal(
        frame: GpuFrameRequest,
        pageATex: PageRenderTextures,
        pageBTex: PageRenderTextures,
        followsDirection: Boolean,
        outgoingRevealRate: Float,
        incomingRevealRate: Float,
        pageAEdgeResidualPx: Float = 0f,
        pageBEdgeResidualPx: Float = 0f
    ) {
        val pageA = pageATex.primary
        val pageB = pageBTex.primary
        val p = frame.progress.coerceIn(0f, 1f)
        val pageARate = if (frame.swipeForward) outgoingRevealRate else incomingRevealRate
        val pageBRate = if (frame.swipeForward) incomingRevealRate else outgoingRevealRate
        val sourceA = (pageA?.leftTravelPx ?: 0) + (pageA?.rightTravelPx ?: 0) * pageARate * p +
            pageAEdgeResidualPx
        val sourceB = (pageB?.leftTravelPx ?: 0) * (1f - pageBRate * (1f - p)) +
            pageBEdgeResidualPx
        if (followsDirection && !frame.swipeForward) {
            if (pageA != null) drawPage(pageATex, 0, sourceA, frame, 1f)
            if (pageB != null) {
                drawPage(pageBTex, ((1f - p) * frame.width).toInt(), sourceB, frame, 1f)
            }
        } else {
            if (pageB != null) drawPage(pageBTex, 0, sourceB, frame, 1f)
            if (pageA != null) {
                drawPage(pageATex, (-p * frame.width).toInt(), sourceA, frame, 1f)
            }
        }
    }

    private fun drawFade(
        frame: GpuFrameRequest,
        pageATex: PageRenderTextures,
        pageBTex: PageRenderTextures
    ) {
        val p = frame.progress.coerceIn(0f, 1f)
        if (pageATex.primary != null) drawFullPage(pageATex, 0, frame, 1f - p)
        if (pageBTex.primary != null) drawFullPage(pageBTex, 0, frame, p)
    }

    private fun drawSoftBlur(
        frame: GpuFrameRequest,
        pageATex: PageRenderTextures,
        pageBTex: PageRenderTextures
    ) {
        val pageA = pageATex.primary
        val pageB = pageBTex.primary
        val p = frame.progress.coerceIn(0f, 1f)
        val eased = p * p * (3f - 2f * p)
        if (pageA != null) drawFullPage(pageATex, 0, frame, 1f - eased)
        if (pageB != null) drawFullPage(pageBTex, 0, frame, eased)
        val blurStrength = (sin(Math.PI * eased).toFloat() * 0.22f).coerceIn(0f, 0.22f)
        if (blurStrength > 0.001f) {
            pageA?.let {
                drawTexture(
                    textureId = it.blurredTextureId,
                    frame = frame,
                    scale = 1f,
                    alpha = (1f - eased) * blurStrength,
                    darkTextureId = pageATex.darkBlendTarget?.blurredTextureId ?: 0,
                    darkMix = pageATex.darkMix,
                    uvOffsetX = staticPageUvOffsetX(it, frame),
                    uvScaleX = staticPageUvScaleX(it, frame)
                )
            }
            pageB?.let {
                drawTexture(
                    textureId = it.blurredTextureId,
                    frame = frame,
                    scale = 1f,
                    alpha = eased * blurStrength,
                    darkTextureId = pageBTex.darkBlendTarget?.blurredTextureId ?: 0,
                    darkMix = pageBTex.darkMix,
                    uvOffsetX = staticPageUvOffsetX(it, frame),
                    uvScaleX = staticPageUvScaleX(it, frame)
                )
            }
        }
    }

    private fun drawDepth(
        frame: GpuFrameRequest,
        pageATex: PageRenderTextures,
        pageBTex: PageRenderTextures
    ) {
        val pageA = pageATex.primary
        val pageB = pageBTex.primary
        val p = frame.progress.coerceIn(0f, 1f)
        if (pageA != null && p < 1f) {
            drawTexture(
                textureId = pageA.textureId,
                frame = frame,
                scale = 1f - 0.22f * p,
                alpha = 1f - p,
                blurredTextureId = pageA.blurredTextureId,
                darkTextureId = pageATex.darkBlendTarget?.textureId ?: 0,
                darkBlurredTextureId = pageATex.darkBlendTarget?.blurredTextureId ?: 0,
                darkMix = pageATex.darkMix,
                uvOffsetX = staticPageUvOffsetX(pageA, frame),
                uvScaleX = staticPageUvScaleX(pageA, frame)
            )
        }
        if (pageB != null && p > 0f) {
            drawTexture(
                textureId = pageB.textureId,
                frame = frame,
                scale = 1.15f - 0.15f * p,
                alpha = p,
                blurredTextureId = pageB.blurredTextureId,
                darkTextureId = pageBTex.darkBlendTarget?.textureId ?: 0,
                darkBlurredTextureId = pageBTex.darkBlendTarget?.blurredTextureId ?: 0,
                darkMix = pageBTex.darkMix,
                uvOffsetX = staticPageUvOffsetX(pageB, frame),
                uvScaleX = staticPageUvScaleX(pageB, frame)
            )
        }
    }

    private fun drawSlideOver(
        frame: GpuFrameRequest,
        pageATex: PageRenderTextures,
        pageBTex: PageRenderTextures,
        pageAEdgeResidualPx: Float = 0f,
        pageBEdgeResidualPx: Float = 0f
    ) {
        val pageA = pageATex.primary
        val pageB = pageBTex.primary
        val p = frame.progress.coerceIn(0f, 1f)
        pageA?.let {
            if (pageAEdgeResidualPx != 0f && it.originalWidth > frame.width) {
                drawPage(pageATex, 0, it.leftTravelPx + pageAEdgeResidualPx, frame, 1f)
            } else {
                drawFullPage(pageATex, 0, frame, 1f)
            }
            if (p > 0f) {
                drawRect(
                    0f,
                    0f,
                    frame.width.toFloat(),
                    frame.height.toFloat(),
                    0f,
                    0f,
                    0f,
                    quantizedAlpha(p * 110f / 255f)
                )
            }
        }
        if (pageB != null && p > 0f) {
            val left = ((1f - p) * frame.width).toInt()
            if (pageBEdgeResidualPx != 0f && pageB.originalWidth > frame.width) {
                drawPage(pageBTex, left, pageB.leftTravelPx + pageBEdgeResidualPx, frame, 1f)
            } else {
                drawFullPage(pageBTex, left, frame, 1f)
            }
            if (left > 0) {
                val stripeWidth = (frame.width * 0.05f).toInt()
                drawRect(
                    (left - stripeWidth).coerceAtLeast(0).toFloat(),
                    0f,
                    (left - (left - stripeWidth).coerceAtLeast(0)).toFloat(),
                    frame.height.toFloat(),
                    0f,
                    0f,
                    0f,
                    120f / 255f
                )
            }
        }
    }

    private fun drawCube(
        frame: GpuFrameRequest,
        pageATex: PageRenderTextures,
        pageBTex: PageRenderTextures
    ) {
        val p = frame.progress.coerceIn(0f, 1f)
        if (pageATex.primary != null && p < 1f) {
            drawCubeFace(pageATex, frame, -90f * p, frame.width.toFloat())
            drawRect(
                0f,
                0f,
                frame.width.toFloat(),
                frame.height.toFloat(),
                0f,
                0f,
                0f,
                quantizedAlpha(p * 180f / 255f)
            )
        }
        if (pageBTex.primary != null && p > 0f) {
            drawCubeFace(pageBTex, frame, 90f * (1f - p), 0f)
            drawRect(
                0f,
                0f,
                frame.width.toFloat(),
                frame.height.toFloat(),
                0f,
                0f,
                0f,
                quantizedAlpha((1f - p) * 180f / 255f)
            )
        }
    }

    private fun drawCubeFace(
        pageTex: PageRenderTextures,
        frame: GpuFrameRequest,
        rotation: Float,
        pivotX: Float
    ) {
        val page = pageTex.primary ?: return
        val uvOffsetX = staticPageUvOffsetX(page, frame)
        val uvScaleX = staticPageUvScaleX(page, frame)
        cubeCamera.save()
        cubeCamera.rotateY(rotation)
        graphicsMatrix.reset()
        cubeCamera.getMatrix(graphicsMatrix)
        cubeCamera.restore()
        graphicsMatrix.preTranslate(-pivotX, -frame.height / 2f)
        graphicsMatrix.postTranslate(pivotX, frame.height / 2f)
        graphicsMatrix.getValues(graphicsMatrixValues)
        graphicsMatrixToGl(graphicsMatrixValues, cubeMatrix)
        GlMatrix.setIdentityM(cubeScaleMatrix, 0)
        GlMatrix.scaleM(
            cubeScaleMatrix,
            0,
            frame.width.toFloat(),
            frame.height.toFloat(),
            1f
        )
        GlMatrix.multiplyMM(modelMatrix, 0, cubeMatrix, 0, cubeScaleMatrix, 0)
        drawTexturedQuad(
            textureId = page.textureId,
            uvOffsetX = uvOffsetX,
            uvOffsetY = 0f,
            uvScaleX = uvScaleX,
            uvScaleY = 1f,
            alpha = 1f,
            darkTextureId = pageTex.darkBlendTarget?.textureId ?: 0,
            darkMix = pageTex.darkMix
        )
        if (frame.entryBlurMix > 0.004f && page.blurredTextureId != 0) {
            val mix = frame.entryBlurMix.coerceIn(0f, 1f)
            drawTexturedQuad(
                textureId = page.blurredTextureId,
                uvOffsetX = uvOffsetX,
                uvOffsetY = 0f,
                uvScaleX = uvScaleX,
                uvScaleY = 1f,
                alpha = mix,
                red = mix,
                green = mix,
                blue = mix,
                darkTextureId = pageTex.darkBlendTarget?.blurredTextureId ?: 0,
                darkMix = pageTex.darkMix
            )
        }
    }

    private fun graphicsMatrixToGl(values: FloatArray, output: FloatArray) {
        output.fill(0f)
        output[0] = values[android.graphics.Matrix.MSCALE_X]
        output[4] = values[android.graphics.Matrix.MSKEW_X]
        output[12] = values[android.graphics.Matrix.MTRANS_X]
        output[1] = values[android.graphics.Matrix.MSKEW_Y]
        output[5] = values[android.graphics.Matrix.MSCALE_Y]
        output[13] = values[android.graphics.Matrix.MTRANS_Y]
        output[3] = values[android.graphics.Matrix.MPERSP_0]
        output[7] = values[android.graphics.Matrix.MPERSP_1]
        output[10] = 1f
        output[15] = values[android.graphics.Matrix.MPERSP_2]
    }

    private fun getPageTexture(
        frame: GpuFrameRequest,
        pageIndex: Int,
        usesParallax: Boolean,
        darkened: Boolean,
        isPrewarm: Boolean = false
    ): PageTexture? {
        val page = frame.state.pages.find { it.pageIndex == pageIndex }
        val isIntentionallyBlank = page == null || page.isBlank ||
            (page.originalId == null && page.croppedFileName == null)

        val bitmapLookupStartedAt = System.nanoTime()
        // Share the full Parallax image across transition modes when it fits in one texture.
        // If either dimension exceeds the device limit, keep the legacy split cache entries.
        val parallaxCandidate = repository.getParallaxBitmap(
            pageIndex, frame.width, frame.height, darkened = darkened
        )
        val candidateBitmap = parallaxCandidate?.bitmap?.takeUnless { it.isRecycled }
        val sharedImage = candidateBitmap != null && PageTextureSizing.canUseSharedTexture(
            candidateBitmap.width,
            candidateBitmap.height,
            maxTextureSize
        )
        val resolvedUsesParallax = sharedImage || usesParallax
        val slot = AssetSlot(pageIndex, resolvedUsesParallax, darkened)
        val key = AssetKey(
            generation = repository.bitmapGeneration,
            darkenedGeneration = if (darkened) repository.darkenedBitmapGeneration else 0L,
            page = page,
            pageIndex = pageIndex,
            width = frame.width,
            height = frame.height,
            usesParallax = resolvedUsesParallax,
            darkened = darkened
        )
        pageTextures[slot]?.let { if (it.key == key) return it }

        val now = System.nanoTime()
        missingAssets[slot]?.let {
            if (it.key == key && now < it.retryAfterNanos) {
                if (!isIntentionallyBlank) missingConfiguredTextureInFrame = true
                return null
            }
        }

        val parallax = if (sharedImage || usesParallax) {
            parallaxCandidate
        } else {
            repository.getCroppedBitmap(pageIndex, frame.width, frame.height, darkened = darkened)?.let {
                WallpaperRepository.ParallaxBitmap(it, 0, 0)
            }
        }
        val bitmapLookupNs = System.nanoTime() - bitmapLookupStartedAt
        val bitmap = parallax?.bitmap
        if (bitmap == null || bitmap.isRecycled) {
            val retryDelayNanos = if (isIntentionallyBlank) {
                BLANK_ASSET_RETRY_NANOS
            } else {
                missingConfiguredTextureInFrame = true
                TRANSIENT_ASSET_RETRY_NANOS
            }
            missingAssets[slot] = MissingAsset(key, now + retryDelayNanos)
            return null
        }

        val primaryUploadStartedAt = System.nanoTime()
        val textureId = uploadBitmap(bitmap)
        val primaryUploadNs = System.nanoTime() - primaryUploadStartedAt
        if (textureId == 0) {
            WallpaperDiagnosticsRecorder.recordTexturePreparation(
                pageIndex, resolvedUsesParallax, darkened, isPrewarm,
                bitmapLookupNs, primaryUploadNs, 0L, 0L
            )
            missingConfiguredTextureInFrame = true
            missingAssets[slot] = MissingAsset(key, now + TRANSIENT_ASSET_RETRY_NANOS)
            return null
        }
        var blurredTextureId = 0
        return try {
            val blurCreationStartedAt = System.nanoTime()
            val blurred = ImageProcessingUtils.createSmoothBlurredCopy(bitmap)
            val blurCreationNs = System.nanoTime() - blurCreationStartedAt
            val blurUploadStartedAt = System.nanoTime()
            try {
                blurredTextureId = uploadBitmap(blurred)
            } finally {
                blurred.recycle()
            }
            val blurUploadNs = System.nanoTime() - blurUploadStartedAt
            WallpaperDiagnosticsRecorder.recordTexturePreparation(
                pageIndex, resolvedUsesParallax, darkened, isPrewarm,
                bitmapLookupNs, primaryUploadNs, blurCreationNs, blurUploadNs
            )
            val texture = PageTexture(
                key = key,
                textureId = textureId,
                blurredTextureId = blurredTextureId,
                originalWidth = bitmap.width,
                originalHeight = bitmap.height,
                leftTravelPx = parallax.leftTravelPx,
                rightTravelPx = parallax.rightTravelPx
            )
            val previous = pageTextures.put(slot, texture)
            previous?.delete()
            missingAssets.remove(slot)
            texture
        } catch (error: Throwable) {
            glDeleteTextures(textureId, blurredTextureId)
            missingConfiguredTextureInFrame = true
            missingAssets[slot] = MissingAsset(key, now + TRANSIENT_ASSET_RETRY_NANOS)
            throw error
        }
    }

    private fun uploadBitmap(source: Bitmap): Int {
        var bitmap = source
        if (bitmap.width > maxTextureSize || bitmap.height > maxTextureSize) {
            val scale = minOf(
                maxTextureSize.toFloat() / bitmap.width,
                maxTextureSize.toFloat() / bitmap.height
            )
            bitmap = Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true
            )
        }
        try {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR
            )
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR
            )
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE
            )
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE
            )
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            val error = GLES20.glGetError()
            if (error != GLES20.GL_NO_ERROR) {
                GLES20.glDeleteTextures(1, ids, 0)
                throw IllegalStateException("Texture upload failed: 0x${error.toString(16)}")
            }
            return ids[0]
        } finally {
            if (bitmap !== source) bitmap.recycle()
        }
    }

    private fun staticPageUvOffsetX(page: PageTexture, frame: GpuFrameRequest): Float =
        if (page.originalWidth <= frame.width) 0f
        else page.leftTravelPx.toFloat() / page.originalWidth

    private fun staticPageUvScaleX(page: PageTexture, frame: GpuFrameRequest): Float =
        if (page.originalWidth <= frame.width) 1f
        else frame.width.toFloat() / page.originalWidth

    private fun drawPage(
        pageTex: PageRenderTextures,
        left: Int,
        sourceLeft: Float,
        frame: GpuFrameRequest,
        alpha: Float
    ) {
        val page = pageTex.primary ?: return
        val darkTextureId = pageTex.darkBlendTarget?.textureId ?: 0
        val darkBlurredTextureId = pageTex.darkBlendTarget?.blurredTextureId ?: 0
        val uvScaleX: Float
        val uvOffsetX: Float
        if (page.originalWidth <= frame.width) {
            uvScaleX = 1f
            uvOffsetX = 0f
        } else {
            val boundedLeft = sourceLeft.coerceIn(0f, (page.originalWidth - frame.width).toFloat())
            uvScaleX = frame.width.toFloat() / page.originalWidth
            uvOffsetX = boundedLeft / page.originalWidth
        }
        drawTextureModel(
            textureId = page.textureId,
            left = left.toFloat(),
            top = 0f,
            width = frame.width.toFloat(),
            height = frame.height.toFloat(),
            alpha = alpha,
            uvOffsetX = uvOffsetX,
            uvScaleX = uvScaleX,
            darkTextureId = darkTextureId,
            darkMix = pageTex.darkMix
        )
        if (frame.entryBlurMix > 0.004f && page.blurredTextureId != 0) {
            val mix = (frame.entryBlurMix * alpha).coerceIn(0f, 1f)
            drawTextureModel(
                textureId = page.blurredTextureId,
                left = left.toFloat(),
                top = 0f,
                width = frame.width.toFloat(),
                height = frame.height.toFloat(),
                alpha = mix,
                uvOffsetX = uvOffsetX,
                uvScaleX = uvScaleX,
                red = mix,
                green = mix,
                blue = mix,
                darkTextureId = darkBlurredTextureId,
                darkMix = pageTex.darkMix
            )
        }
    }

    private fun drawFullPage(
        pageTex: PageRenderTextures,
        left: Int,
        frame: GpuFrameRequest,
        alpha: Float
    ) {
        val page = pageTex.primary ?: return
        // Keep the static viewport centered inside a shared texture with extra Parallax reach.
        drawPage(pageTex, left, page.leftTravelPx.toFloat(), frame, alpha)
    }

    private fun drawTexture(
        textureId: Int,
        frame: GpuFrameRequest,
        scale: Float,
        alpha: Float,
        blurredTextureId: Int = 0,
        darkTextureId: Int = 0,
        darkBlurredTextureId: Int = 0,
        darkMix: Float = 0f,
        uvOffsetX: Float = 0f,
        uvScaleX: Float = 1f
    ) {
        val width = frame.width * scale
        val height = frame.height * scale
        drawTextureModel(
            textureId = textureId,
            left = (frame.width - width) / 2f,
            top = (frame.height - height) / 2f,
            width = width,
            height = height,
            alpha = alpha,
            uvOffsetX = uvOffsetX,
            uvScaleX = uvScaleX,
            darkTextureId = darkTextureId,
            darkMix = darkMix
        )
        if (frame.entryBlurMix > 0.004f && blurredTextureId != 0) {
            val mix = (frame.entryBlurMix * alpha).coerceIn(0f, 1f)
            drawTextureModel(
                textureId = blurredTextureId,
                left = (frame.width - width) / 2f,
                top = (frame.height - height) / 2f,
                width = width,
                height = height,
                alpha = mix,
                red = mix,
                green = mix,
                blue = mix,
                uvOffsetX = uvOffsetX,
                uvScaleX = uvScaleX,
                darkTextureId = darkBlurredTextureId,
                darkMix = darkMix
            )
        }
    }

    private fun drawTextureModel(
        textureId: Int,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        alpha: Float,
        uvOffsetX: Float = 0f,
        uvScaleX: Float = 1f,
        red: Float = 1f,
        green: Float = 1f,
        blue: Float = 1f,
        darkTextureId: Int = 0,
        darkMix: Float = 0f
    ) {
        GlMatrix.setIdentityM(modelMatrix, 0)
        GlMatrix.translateM(modelMatrix, 0, left, top, 0f)
        GlMatrix.scaleM(modelMatrix, 0, width, height, 1f)
        drawTexturedQuad(
            textureId = textureId,
            uvOffsetX = uvOffsetX,
            uvOffsetY = 0f,
            uvScaleX = uvScaleX,
            uvScaleY = 1f,
            alpha = alpha,
            red = red,
            green = green,
            blue = blue,
            darkTextureId = darkTextureId,
            darkMix = darkMix
        )
    }

    private fun drawTexturedQuad(
        textureId: Int,
        uvOffsetX: Float,
        uvOffsetY: Float,
        uvScaleX: Float,
        uvScaleY: Float,
        alpha: Float,
        red: Float = 1f,
        green: Float = 1f,
        blue: Float = 1f,
        darkTextureId: Int = 0,
        darkMix: Float = 0f
    ) {
        val effectiveDarkMix = if (darkTextureId != 0 && darkMix > 0.001f) {
            darkMix.coerceIn(0f, 1f)
        } else {
            0f
        }
        GlMatrix.multiplyMM(mvpMatrix, 0, projectionMatrix, 0, modelMatrix, 0)
        GLES20.glUseProgram(textureProgram)
        bindQuad(textureProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(textureProgram, "uTexture"), 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(
            GLES20.GL_TEXTURE_2D,
            if (effectiveDarkMix > 0f) darkTextureId else textureId
        )
        GLES20.glUniform1i(GLES20.glGetUniformLocation(textureProgram, "uDarkTexture"), 1)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(textureProgram, "uDarkMix"), effectiveDarkMix)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniformMatrix4fv(
            GLES20.glGetUniformLocation(textureProgram, "uMvp"),
            1,
            false,
            mvpMatrix,
            0
        )
        GLES20.glUniform2f(
            GLES20.glGetUniformLocation(textureProgram, "uUvOffset"),
            uvOffsetX,
            uvOffsetY
        )
        GLES20.glUniform2f(
            GLES20.glGetUniformLocation(textureProgram, "uUvScale"),
            uvScaleX,
            uvScaleY
        )
        GLES20.glUniform4f(
            GLES20.glGetUniformLocation(textureProgram, "uColor"),
            red,
            green,
            blue,
            quantizedAlpha(alpha)
        )
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun drawRect(
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        red: Float,
        green: Float,
        blue: Float,
        alpha: Float
    ) {
        if (width <= 0f || height <= 0f || alpha <= 0f) return
        GlMatrix.setIdentityM(modelMatrix, 0)
        GlMatrix.translateM(modelMatrix, 0, left, top, 0f)
        GlMatrix.scaleM(modelMatrix, 0, width, height, 1f)
        drawTexturedQuad(whiteTexture, 0f, 0f, 1f, 1f, alpha, red, green, blue)
    }

    private fun drawMotionBlur(frame: GpuFrameRequest) {
        val radius = ceil(frame.motionBlurRadius.toFloat() * motionBlurWidth / frame.width)
            .toInt()
            .coerceIn(1, MAX_BLUR_RADIUS)
        GlMatrix.setIdentityM(modelMatrix, 0)
        GlMatrix.scaleM(modelMatrix, 0, frame.width.toFloat(), frame.height.toFloat(), 1f)
        GlMatrix.multiplyMM(mvpMatrix, 0, projectionMatrix, 0, modelMatrix, 0)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(blurProgram)
        bindQuad(blurProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, motionBlurTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(blurProgram, "uTexture"), 0)
        GLES20.glUniformMatrix4fv(
            GLES20.glGetUniformLocation(blurProgram, "uMvp"),
            1,
            false,
            mvpMatrix,
            0
        )
        GLES20.glUniform1i(GLES20.glGetUniformLocation(blurProgram, "uRadius"), radius)
        val sampleStep = if (radius < MAX_BLUR_TAPS) {
            1f / motionBlurWidth
        } else {
            radius.toFloat() / (MAX_BLUR_TAPS - 1).toFloat() / motionBlurWidth
        }
        GLES20.glUniform1f(
            GLES20.glGetUniformLocation(blurProgram, "uSampleStep"),
            sampleStep
        )
        GLES20.glUniform1f(
            GLES20.glGetUniformLocation(blurProgram, "uDirection"),
            if (frame.motionBlurDirection > 0) -1f else 1f
        )
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun ensureMotionBlurTarget(screenWidth: Int, screenHeight: Int) {
        val width = (screenWidth / 2).coerceAtLeast(1)
        val height = (screenHeight / 2).coerceAtLeast(1)
        if (motionBlurTexture != 0 && motionBlurWidth == width && motionBlurHeight == height) return
        releaseMotionBlurTarget()
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        motionBlurTexture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, motionBlurTexture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            width,
            height,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            null
        )
        GLES20.glGenFramebuffers(1, ids, 0)
        motionBlurFramebuffer = ids[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, motionBlurFramebuffer)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            motionBlurTexture,
            0
        )
        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            throw IllegalStateException("Motion blur framebuffer is incomplete")
        }
        motionBlurWidth = width
        motionBlurHeight = height
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun drawDebugIndicators(frame: GpuFrameRequest) {
        val showsOffsetOverlay = frame.state.showOffsetDebugOverlay
        val showsFrameIndicator = frame.state.showFrameDebugIndicator && frame.isVisible
        val showsSignalOverlay = frame.state.showSignalDebugOverlay && frame.signalOverlayLines.isNotEmpty()
        if (!showsOffsetOverlay && !showsFrameIndicator && !showsSignalOverlay) return
        if (showsOffsetOverlay || showsFrameIndicator) {
            ensureDebugTextures(frame.density)
        }
        if (showsOffsetOverlay) drawOffsetDebugOverlay(frame)
        if (showsSignalOverlay) drawSignalDebugOverlay(frame)
        if (showsFrameIndicator) {
            val density = frame.density
            val size = 28f * density
            val margin = 20f * density
            val left = frame.width - size - margin
            val top = margin
            val border = 2f * density
            drawRect(left, top, size, border, 1f, 1f, 1f, 1f)
            drawRect(left, top + size - border, size, border, 1f, 1f, 1f, 1f)
            drawRect(left, top + border, border, size - 2f * border, 1f, 1f, 1f, 1f)
            drawRect(
                left + size - border,
                top + border,
                border,
                size - 2f * border,
                1f,
                1f,
                1f,
                1f
            )
            drawRect(
                left + border,
                top + border,
                size - 2f * border,
                size - 2f * border,
                Color.red(frame.frameDebugColor) / 255f,
                Color.green(frame.frameDebugColor) / 255f,
                Color.blue(frame.frameDebugColor) / 255f,
                1f
            )
        }
    }

    private fun drawSignalDebugOverlay(frame: GpuFrameRequest) {
        val lines = frame.signalOverlayLines
        if (lines.isEmpty()) return
        val density = frame.density
        if (signalCardTexture == 0 || signalCardLines != lines || signalCardDensity != density) {
            if (signalCardTexture != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(signalCardTexture), 0)
                signalCardTexture = 0
            }
            signalCardLines = lines
            signalCardDensity = density

            val cardWidth = minOf(352f * density, (frame.width - 20f * density).coerceAtLeast(180f))
            val textSizePx = 10.5f * density
            val lineHeightPx = 15f * density
            val headerHeightPx = 22f * density
            val padPx = 12f * density
            val cardHeight = padPx * 2f + headerHeightPx + lines.size * lineHeightPx
            val bmpW = ceil(cardWidth).toInt().coerceAtLeast(1)
            val bmpH = ceil(cardHeight).toInt().coerceAtLeast(1)
            signalCardWidthPx = bmpW
            signalCardHeightPx = bmpH

            val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(228, 15, 23, 42)
            }
            canvas.drawRoundRect(
                RectF(0f, 0f, bmpW.toFloat(), bmpH.toFloat()),
                14f * density,
                14f * density,
                bgPaint
            )
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(140, 56, 189, 248)
                style = Paint.Style.STROKE
                strokeWidth = 1.5f * density
            }
            canvas.drawRoundRect(
                RectF(density, density, bmpW - density, bmpH - density),
                14f * density,
                14f * density,
                borderPaint
            )
            val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(125, 211, 252)
                textSize = 11.5f * density
                isFakeBoldText = true
            }
            canvas.drawText("Live Signal Diagnostics", padPx, padPx + 11.5f * density, titlePaint)

            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(226, 232, 240)
                textSize = textSizePx
                typeface = android.graphics.Typeface.MONOSPACE
            }
            var y = padPx + headerHeightPx + 10.5f * density
            lines.forEachIndexed { index, line ->
                linePaint.color = when {
                    index < 2 -> Color.rgb(167, 243, 208)
                    index == 2 && line.startsWith("CMD:") -> Color.rgb(253, 230, 138)
                    else -> Color.rgb(226, 232, 240)
                }
                canvas.drawText(line, padPx, y, linePaint)
                y += lineHeightPx
            }
            signalCardTexture = uploadBitmap(bmp)
            bmp.recycle()
        }

        val top = if (frame.state.showOffsetDebugOverlay) 186f * density else 96f * density
        val left = ((frame.width - signalCardWidthPx) / 2f).coerceAtLeast(8f * density)
        drawTextureModel(
            textureId = signalCardTexture,
            left = left,
            top = top,
            width = signalCardWidthPx.toFloat(),
            height = signalCardHeightPx.toFloat(),
            alpha = 1f
        )
    }

    private fun ensureDebugTextures(density: Float) {
        if (debugCardTexture != 0 && debugTextureDensity == density) return
        if (debugCardTexture != 0) glDeleteTextures(debugCardTexture, debugCircleTexture)
        debugTextureDensity = density
        val width = ceil(240f * density).toInt().coerceAtLeast(1)
        val height = ceil(82f * density).toInt().coerceAtLeast(1)
        val card = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(card)
        val background = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 22, 28, 40)
        }
        canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), 12f * density, 12f * density, background)
        val labels = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.LTGRAY
            textSize = 11f * density
        }
        labels.textAlign = Paint.Align.CENTER
        canvas.drawText("Launcher offset received", width / 2f, 19f * density, labels)
        labels.textAlign = Paint.Align.LEFT
        canvas.drawText("X", 16f * density, 45f * density, labels)
        canvas.drawText("Y", 16f * density, 68f * density, labels)
        debugCardTexture = uploadBitmap(card)
        card.recycle()

        val circle = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        Canvas(circle).drawCircle(32f, 32f, 31f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        debugCircleTexture = uploadBitmap(circle)
        circle.recycle()
    }

    private fun drawOffsetDebugOverlay(frame: GpuFrameRequest) {
        val density = frame.density
        val cardWidth = 240f * density
        val cardHeight = 82f * density
        val left = (frame.width - cardWidth) / 2f
        val top = 20f * density
        drawTextureModel(debugCardTexture, left, top, cardWidth, cardHeight, 1f)
        val trackStart = left + 42f * density
        val trackEnd = left + cardWidth - 16f * density
        val trackWidth = trackEnd - trackStart
        val lineHeight = 3f * density
        val xY = top + 41f * density
        val yY = top + 64f * density
        drawRect(trackStart, xY - lineHeight / 2f, trackWidth, lineHeight, 210f / 255f, 220f / 255f, 235f / 255f, 150f / 255f)
        drawRect(trackStart, yY - lineHeight / 2f, trackWidth, lineHeight, 210f / 255f, 220f / 255f, 235f / 255f, 150f / 255f)
        frame.receivedXOffset?.let { offset ->
            drawDebugDot(trackStart + trackWidth * offset.coerceIn(0f, 1f), xY, 5f * density, 80f / 255f, 220f / 255f, 1f)
        }
        frame.receivedYOffset?.let { offset ->
            drawDebugDot(trackStart + trackWidth * offset.coerceIn(0f, 1f), yY, 5f * density, 1f, 180f / 255f, 0f)
        }
    }

    private fun drawDebugDot(
        centerX: Float,
        centerY: Float,
        radius: Float,
        red: Float,
        green: Float,
        blue: Float
    ) {
        GlMatrix.setIdentityM(modelMatrix, 0)
        GlMatrix.translateM(modelMatrix, 0, centerX - radius, centerY - radius, 0f)
        GlMatrix.scaleM(modelMatrix, 0, radius * 2f, radius * 2f, 1f)
        drawTexturedQuad(debugCircleTexture, 0f, 0f, 1f, 1f, 1f, red, green, blue)
    }

    private fun bindQuad(program: Int) {
        val position = GLES20.glGetAttribLocation(program, "aPosition")
        val texCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
        quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(position)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
        quadBuffer.position(2)
        GLES20.glEnableVertexAttribArray(texCoord)
        GLES20.glVertexAttribPointer(texCoord, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
        quadBuffer.position(0)
    }

    private fun createSolidTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val pixel = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        pixel.put(byteArrayOf(-1, -1, -1, -1)).position(0)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            1,
            1,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            pixel
        )
        return ids[0]
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        if (status[0] == 0) {
            val message = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw IllegalStateException("Shader link failed: $message")
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val message = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("Shader compilation failed: $message")
        }
        return shader
    }

    private fun quantizedAlpha(alpha: Float): Float =
        (alpha.coerceIn(0f, 1f) * 255f).toInt() / 255f

    private fun glDeleteTextures(first: Int, second: Int) {
        val ids = intArrayOf(first, second).filter { it != 0 }.toIntArray()
        if (ids.isNotEmpty()) GLES20.glDeleteTextures(ids.size, ids, 0)
    }

    private fun releasePageTextures() {
        pageTextures.values.forEach { it.delete() }
        pageTextures.clear()
        missingAssets.clear()
    }

    private fun releaseMotionBlurTarget() {
        if (motionBlurFramebuffer != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(motionBlurFramebuffer), 0)
        }
        if (motionBlurTexture != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(motionBlurTexture), 0)
        }
        motionBlurFramebuffer = 0
        motionBlurTexture = 0
        motionBlurWidth = 0
        motionBlurHeight = 0
    }

    private fun detachWindowSurface() {
        val display = eglDisplay ?: return
        EGL14.eglMakeCurrent(
            display,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT
        )
        eglSurface?.let { EGL14.eglDestroySurface(display, it) }
        eglSurface = null
        boundWindowSurface = null
    }

    private fun destroyGl() {
        val display = eglDisplay
        if (display != null && eglContext != null) {
            EGL14.eglMakeCurrent(
                display,
                eglSurface ?: EGL14.EGL_NO_SURFACE,
                eglSurface ?: EGL14.EGL_NO_SURFACE,
                eglContext
            )
            releasePageTextures()
            releaseMotionBlurTarget()
            glDeleteTextures(debugCardTexture, debugCircleTexture)
            if (signalCardTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(signalCardTexture), 0)
            if (whiteTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(whiteTexture), 0)
            if (textureProgram != 0) GLES20.glDeleteProgram(textureProgram)
            if (blurProgram != 0) GLES20.glDeleteProgram(blurProgram)
        }
        debugCardTexture = 0
        debugCircleTexture = 0
        debugTextureDensity = 0f
        signalCardTexture = 0
        signalCardLines = emptyList()
        signalCardDensity = 0f
        whiteTexture = 0
        textureProgram = 0
        blurProgram = 0
        if (display != null) {
            eglSurface?.let { EGL14.eglDestroySurface(display, it) }
            eglContext?.let { EGL14.eglDestroyContext(display, it) }
            EGL14.eglTerminate(display)
        }
        eglSurface = null
        boundWindowSurface = null
        eglContext = null
        eglConfig = null
        eglDisplay = null
    }

    companion object {
        private const val TAG = "GpuWallpaperRenderer"
        private const val MAX_BLUR_RADIUS = 511
        private const val MAX_BLUR_TAPS = 32
        private const val MAX_CONSECUTIVE_GL_FAILURES = 3
        private const val ASSET_RETRY_DELAY_MS = 110L
        private const val TRANSIENT_RETRY_DELAY_MS = 16L
        private const val PAGE_TEXTURE_PREWARM_DELAY_MS = 500L
        private const val PAGE_TEXTURE_PREWARM_RETRY_MS = 120L
        private const val PAGE_TEXTURE_PREWARM_STEP_DELAY_MS = 16L
        private const val TRANSIENT_ASSET_RETRY_NANOS = 100_000_000L
        private const val BLANK_ASSET_RETRY_NANOS = 2_000_000_000L
        private const val TEXTURE_VERTEX_SHADER = """
            uniform mat4 uMvp;
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying highp vec2 vTexCoord;
            void main() {
                gl_Position = uMvp * vec4(aPosition, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """
        private const val TEXTURE_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTexture;
            uniform sampler2D uDarkTexture;
            uniform float uDarkMix;
            uniform vec2 uUvOffset;
            uniform vec2 uUvScale;
            uniform vec4 uColor;
            varying highp vec2 vTexCoord;
            void main() {
                vec2 uv = vTexCoord * uUvScale + uUvOffset;
                vec4 base = texture2D(uTexture, uv);
                if (uDarkMix > 0.001) {
                    vec4 darkSample = texture2D(uDarkTexture, uv);
                    base = mix(base, darkSample, uDarkMix);
                }
                gl_FragColor = base * uColor;
            }
        """
        private const val BLUR_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTexture;
            uniform int uRadius;
            uniform float uSampleStep;
            uniform float uDirection;
            varying highp vec2 vTexCoord;
            void main() {
                vec2 uv = vec2(vTexCoord.x, 1.0 - vTexCoord.y);
                vec4 sum = vec4(0.0);
                for (int i = 0; i < 32; i++) {
                    if (i > uRadius) break;
                    float offset = float(i) * uSampleStep * uDirection;
                    vec2 sampleUv = clamp(uv + vec2(offset, 0.0), vec2(0.0), vec2(1.0));
                    sum += texture2D(uTexture, sampleUv);
                }
                gl_FragColor = sum / min(float(uRadius) + 1.0, 32.0);
            }
        """
    }
}
