package com.wifimapper.app.domain.slam

import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.wifimapper.app.data.model.Point2D
import com.wifimapper.app.data.model.Pose2D
import com.wifimapper.app.data.model.TrackingFrame
import com.wifimapper.app.data.model.TrackingMode
import com.wifimapper.app.data.model.TrackingStatus
import com.wifimapper.app.data.model.WallSegment
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.atan2
import kotlin.math.hypot

class ArCoreSlamTracker(
    private val context: Context
) : SpatialTracker {

    override val mode: TrackingMode = TrackingMode.ARCORE_SLAM

    private val _trackingFlow = MutableStateFlow(
        TrackingFrame(
            pose = Pose2D(Point2D(0f, 0f), 0f),
            detectedWalls = emptyList(),
            status = TrackingStatus.STOPPED
        )
    )
    override val trackingFlow: StateFlow<TrackingFrame> = _trackingFlow.asStateFlow()

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var session: Session? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var cameraTextureId: Int = 0

    @Volatile
    private var isRunning = false
    private var originOffset: Point2D? = null

    companion object {
        private const val UPDATE_INTERVAL_MS = 50L
        private const val MIN_WALL_LENGTH_METERS = 0.35f

        fun isArCoreSupported(context: Context): Boolean {
            return try {
                val availability = ArCoreApk.getInstance().checkAvailability(context)
                availability.isSupported
            } catch (_: Throwable) {
                false
            }
        }
    }

    override fun start() {
        if (isRunning) return
        isRunning = true
        _trackingFlow.value = _trackingFlow.value.copy(
            status = TrackingStatus.INITIALIZING,
            statusMessage = "Starting ARCore SLAM..."
        )

        val thread = HandlerThread("ArCoreSlamThread").apply { start() }
        workerThread = thread
        val handler = Handler(thread.looper)
        workerHandler = handler

        handler.post {
            try {
                initHeadlessEgl()
                val arSession = Session(context).apply {
                    val config = Config(this).apply {
                        planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                        updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                        focusMode = Config.FocusMode.AUTO
                        if (isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
                            depthMode = Config.DepthMode.AUTOMATIC
                        }
                    }
                    configure(config)
                    setCameraTextureName(cameraTextureId)
                    resume()
                }
                session = arSession
                handler.post(framePumpRunnable)
            } catch (e: Exception) {
                _trackingFlow.value = _trackingFlow.value.copy(
                    status = TrackingStatus.ERROR,
                    statusMessage = "ARCore unavailable: ${e.localizedMessage ?: e.javaClass.simpleName}"
                )
                cleanupSessionAndEgl()
                isRunning = false
            }
        }
    }

    override fun stop() {
        if (!isRunning) return
        isRunning = false
        val handler = workerHandler
        val thread = workerThread
        handler?.removeCallbacks(framePumpRunnable)
        handler?.post {
            cleanupSessionAndEgl()
            thread?.quitSafely()
        }
        workerHandler = null
        workerThread = null
        _trackingFlow.value = _trackingFlow.value.copy(
            status = TrackingStatus.STOPPED,
            statusMessage = "Paused"
        )
    }

    override fun resetOrigin() {
        originOffset = null
    }

    private val framePumpRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val arSession = session ?: return

            try {
                val frame = arSession.update()
                val camera = frame.camera

                when (camera.trackingState) {
                    TrackingState.TRACKING -> {
                        val pose = camera.displayOrientedPose
                        val rawPoint = Point2D(pose.tx(), pose.tz())
                        val offset = originOffset ?: rawPoint.also { originOffset = it }
                        val normalizedPos = Point2D(rawPoint.x - offset.x, rawPoint.y - offset.y)

                        val zAxis = pose.zAxis
                        val yaw = atan2(-zAxis[2], -zAxis[0])
                        val walls = extractVerticalWalls(arSession, offset)

                        _trackingFlow.value = TrackingFrame(
                            pose = Pose2D(normalizedPos, yaw),
                            detectedWalls = walls,
                            status = TrackingStatus.TRACKING,
                            statusMessage = "ARCore Tracking (${walls.size} walls)"
                        )
                    }

                    TrackingState.PAUSED -> {
                        _trackingFlow.value = _trackingFlow.value.copy(
                            status = TrackingStatus.LOST_TRACKING,
                            statusMessage = "Move phone slowly with camera uncovered..."
                        )
                    }

                    TrackingState.STOPPED -> {
                        _trackingFlow.value = _trackingFlow.value.copy(status = TrackingStatus.STOPPED)
                    }
                }
            } catch (e: Exception) {
                _trackingFlow.value = _trackingFlow.value.copy(
                    status = TrackingStatus.LOST_TRACKING,
                    statusMessage = "Frame warning: ${e.localizedMessage}"
                )
            }

            if (isRunning) {
                workerHandler?.postDelayed(this, UPDATE_INTERVAL_MS)
            }
        }
    }

    private fun extractVerticalWalls(arSession: Session, offset: Point2D): List<WallSegment> {
        val segments = mutableListOf<WallSegment>()
        val planes = arSession.getAllTrackables(Plane::class.java)

        for (plane in planes) {
            if (plane.type != Plane.Type.VERTICAL) continue
            if (plane.trackingState != TrackingState.TRACKING) continue
            if (plane.subsumedBy != null) continue

            val polygon = plane.polygon ?: continue
            val vertexCount = polygon.limit() / 2
            if (vertexCount < 2) continue

            val centerPose = plane.centerPose
            val worldPts = ArrayList<Point2D>(vertexCount)

            for (i in 0 until vertexCount) {
                val lx = polygon.get(i * 2)
                val lz = polygon.get(i * 2 + 1)
                val world = centerPose.transformPoint(floatArrayOf(lx, 0f, lz))
                worldPts.add(Point2D(world[0] - offset.x, world[2] - offset.y))
            }

            var bestA = worldPts[0]
            var bestB = worldPts[1]
            var maxDist = 0f
            for (i in worldPts.indices) {
                for (j in i + 1 until worldPts.size) {
                    val d = hypot(worldPts[i].x - worldPts[j].x, worldPts[i].y - worldPts[j].y)
                    if (d > maxDist) {
                        maxDist = d
                        bestA = worldPts[i]
                        bestB = worldPts[j]
                    }
                }
            }

            if (maxDist >= MIN_WALL_LENGTH_METERS) {
                segments.add(
                    WallSegment(
                        id = "ar_plane_${plane.hashCode()}",
                        start = bestA,
                        end = bestB,
                        isManual = false
                    )
                )
            }
        }
        return segments
    }

    private fun initHeadlessEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "EGL init failed" }

        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
        val config = configs[0] ?: error("No EGLConfig found")

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)

        val surfaceAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, config, surfaceAttribs, 0)

        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            "eglMakeCurrent failed"
        }

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        cameraTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
    }

    private fun cleanupSessionAndEgl() {
        runCatching {
            session?.pause()
            session?.close()
        }
        session = null

        if (cameraTextureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(cameraTextureId), 0)
            cameraTextureId = 0
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
    }
}
