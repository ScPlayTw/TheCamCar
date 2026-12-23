package com.scplaytw.thecamcar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow

data class HandSkeleton(
    val landmarks: List<PointF>, // Normalized coordinates (0.0 .. 1.0)
    val isLeftHand: Boolean,
    val gear: String,
    val pinchStart: PointF?, // landmark[4]
    val pinchEnd: PointF?,   // landmark[8]
    val steerCenter: PointF?,
    val steerOffsetY: Float
)

data class GestureFrame(
    val hands: List<HandSkeleton> = emptyList(),
    val gear: String = "D",
    val throttle: Float = 0.0f,
    val steer: Float = 0.0f,
    val errorMessage: String? = null
)

class HandGestureProcessor(
    private val context: Context,
    private val onGestureUpdated: (throttle: Float, steer: Float) -> Unit
) : ImageAnalysis.Analyzer {

    companion object {
        private const val TAG = "HandGestureProcessor"
        private const val MODEL_NAME = "hand_landmarker.task"

        // Skeleton connections between landmark indices
        val HAND_CONNECTIONS = listOf(
            Pair(0, 1), Pair(1, 2), Pair(2, 3), Pair(3, 4),        // Thumb
            Pair(0, 5), Pair(5, 6), Pair(6, 7), Pair(7, 8),        // Index
            Pair(5, 9), Pair(9, 10), Pair(10, 11), Pair(11, 12),   // Middle
            Pair(9, 13), Pair(13, 14), Pair(14, 15), Pair(15, 16), // Ring
            Pair(13, 17), Pair(0, 17), Pair(17, 18), Pair(18, 19), Pair(19, 20) // Pinky
        )
    }

    private val _gestureFrame = MutableStateFlow(GestureFrame())
    val gestureFrame: StateFlow<GestureFrame> = _gestureFrame.asStateFlow()

    private var handLandmarker: HandLandmarker? = null

    init {
        initHandLandmarker()
    }

    private fun initHandLandmarker() {
        try {
            val assetList = context.assets.list("") ?: emptyArray()
            if (!assetList.contains(MODEL_NAME)) {
                val msg = "Missing $MODEL_NAME in assets! Please place hand_landmarker.task into app/src/main/assets/"
                Log.e(TAG, msg)
                _gestureFrame.value = GestureFrame(errorMessage = msg)
                return
            }

            try {
                handLandmarker = createLandmarker(Delegate.GPU)
                Log.i(TAG, "MediaPipe HandLandmarker initialized successfully with GPU delegate.")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to initialize HandLandmarker with GPU delegate, falling back to CPU.", e)
                handLandmarker = createLandmarker(Delegate.CPU)
                Log.i(TAG, "MediaPipe HandLandmarker initialized successfully with CPU delegate.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing HandLandmarker", e)
            _gestureFrame.value = GestureFrame(errorMessage = "Init error: ${e.localizedMessage}")
        }
    }

    private fun createLandmarker(delegate: Delegate): HandLandmarker {
        val baseOptions = BaseOptions.builder()
            .setDelegate(delegate)
            .setModelAssetPath(MODEL_NAME)
            .build()

        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(baseOptions)
            .setMinHandDetectionConfidence(0.5f)
            .setMinHandPresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .setNumHands(2)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setResultListener { result: HandLandmarkerResult, _: MPImage ->
                handleLandmarkResult(result)
            }
            .setErrorListener { error: RuntimeException ->
                Log.e(TAG, "MediaPipe Error: ${error.message}")
            }
            .build()

        return HandLandmarker.createFromOptions(context, options)
    }

    override fun analyze(imageProxy: ImageProxy) {
        val landmarker = handLandmarker
        if (landmarker == null) {
            imageProxy.close()
            return
        }

        val frameTimeMs = SystemClock.uptimeMillis()

        try {
            val bitmap = imageProxy.toBitmap()
            val rotation = imageProxy.imageInfo.rotationDegrees

            val matrix = Matrix().apply {
                postRotate(rotation.toFloat())
                postScale(-1.0f, 1.0f)
            }

            val mirroredBitmap = Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
            )

            val mpImage: MPImage = BitmapImageBuilder(mirroredBitmap).build()
            landmarker.detectAsync(mpImage, frameTimeMs)

        } catch (e: Exception) {
            Log.e(TAG, "Error analyzing frame", e)
        } finally {
            imageProxy.close()
        }
    }

    private fun handleLandmarkResult(result: HandLandmarkerResult) {
        val landmarksList = result.landmarks()
        if (landmarksList.isEmpty()) {
            _gestureFrame.value = GestureFrame(
                hands = emptyList(),
                gear = "D",
                throttle = 0.0f,
                steer = 0.0f
            )
            onGestureUpdated(0.0f, 0.0f)
            return
        }

        val handSkeletons = mutableListOf<HandSkeleton>()

        var leftHandThrottle = 0.0f
        var currentGear = "D"
        var hasLeftHand = false

        var rightHandSteer = 0.0f
        var hasRightHand = false

        for (handLandmarks in landmarksList) {
            if (handLandmarks.size < 21) continue

            val points = handLandmarks.map { PointF(it.x(), it.y()) }
            val wrist = points[0]

            val isLeftHalf = wrist.x < 0.5f

            if (isLeftHalf) {
                hasLeftHand = true
                val palmSize = dist(points[0], points[9])
                val pinchDist = dist(points[4], points[8])

                val ratio = if (palmSize > 0.001f) pinchDist / palmSize else 0.0f
                // User tuned throttle parameters:
                // minRatio = 0.28f: Comfortable deadzone prevent accidental triggers
                // minActiveThrottle = 0.05f: 5% throttle baseline for the user's ideal creeping speed ("最舒服的慢走")
                // maxRatio = 1.35f: Natural full open hand reaches 100% full throttle
                val minRatio = 0.28f
                val maxRatio = 1.35f
                val minActiveThrottle = 0.05f

                val speed = if (ratio <= minRatio) {
                    0.0f
                } else {
                    val norm = ((ratio - minRatio) / (maxRatio - minRatio)).coerceIn(0.0f, 1.0f)
                    minActiveThrottle + (1.0f - minActiveThrottle) * norm.pow(1.5f)
                }

                val distTipToWrist = dist(points[12], points[0])
                val distPipToWrist = dist(points[10], points[0])

                if (distTipToWrist < distPipToWrist) {
                    currentGear = "R"
                    leftHandThrottle = -speed
                } else {
                    currentGear = "D"
                    leftHandThrottle = speed
                }

                handSkeletons.add(
                    HandSkeleton(
                        landmarks = points,
                        isLeftHand = true,
                        gear = currentGear,
                        pinchStart = points[4],
                        pinchEnd = points[8],
                        steerCenter = null,
                        steerOffsetY = 0.0f
                    )
                )
            } else {
                hasRightHand = true
                val handY = (points[0].y + points[9].y) / 2.0f
                val offsetY = handY - 0.5f
                // Smooth steering curve:
                // deadzone = 0.035f (3.5% height), maxRange = 0.15f (15% height)
                // Allows gentle, natural hand movements to comfortably control steering
                val deadzone = 0.035f
                val maxRange = 0.15f
                val absOffset = abs(offsetY)

                if (absOffset < deadzone) {
                    rightHandSteer = 0.0f
                } else {
                    val norm = ((absOffset - deadzone) / (maxRange - deadzone)).coerceIn(0.0f, 1.0f)
                    val curvedSteer = norm * norm
                    rightHandSteer = if (offsetY < 0) -curvedSteer else curvedSteer
                }

                handSkeletons.add(
                    HandSkeleton(
                        landmarks = points,
                        isLeftHand = false,
                        gear = "D",
                        pinchStart = null,
                        pinchEnd = null,
                        steerCenter = PointF(0.75f, handY),
                        steerOffsetY = offsetY
                    )
                )
            }
        }

        val finalThrottle = if (hasLeftHand) leftHandThrottle else 0.0f
        val finalSteer = if (hasRightHand) rightHandSteer else 0.0f

        _gestureFrame.value = GestureFrame(
            hands = handSkeletons,
            gear = if (hasLeftHand) currentGear else "D",
            throttle = finalThrottle,
            steer = finalSteer
        )

        onGestureUpdated(finalThrottle, finalSteer)
    }

    private fun dist(p1: PointF, p2: PointF): Float {
        return hypot(p1.x - p2.x, p1.y - p2.y)
    }

    fun close() {
        try {
            handLandmarker?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing HandLandmarker", e)
        }
        handLandmarker = null
    }
}
