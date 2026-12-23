package com.scplaytw.thecamcar

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.scplaytw.thecamcar.ui.theme.TheCamCarTheme
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {

    private lateinit var bleCarController: BleCarController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        hideSystemUI()

        bleCarController = BleCarController(this)

        setContent {
            TheCamCarTheme {
                MainScreen(bleCarController = bleCarController)
            }
        }
    }

    private fun hideSystemUI() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onPause() {
        super.onPause()
        bleCarController.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        bleCarController.disconnect()
    }
}

@Composable
fun MainScreen(bleCarController: BleCarController) {
    val context = LocalContext.current

    val requiredPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }
    }

    var permissionsGranted by remember {
        mutableStateOf(
            requiredPermissions.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        permissionsGranted = results.values.all { it }
    }

    LaunchedEffect(Unit) {
        if (!permissionsGranted) {
            permissionLauncher.launch(requiredPermissions)
        }
    }

    if (!permissionsGranted) {
        PermissionRequestUI(onRequestPermissions = { permissionLauncher.launch(requiredPermissions) })
    } else {
        CameraCarControlContent(bleCarController = bleCarController)
    }
}

@Composable
fun CameraCarControlContent(bleCarController: BleCarController) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val connectionState by bleCarController.connectionState.collectAsState()

    val handProcessor = remember {
        HandGestureProcessor(
            context = context,
            onGestureUpdated = { throttle, steer ->
                bleCarController.updateControl(throttle, steer)
            }
        )
    }

    val gestureFrame by handProcessor.gestureFrame.collectAsState()

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                bleCarController.onPause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            handProcessor.close()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // CameraX Preview
        CameraPreviewView(
            modifier = Modifier.fillMaxSize(),
            handProcessor = handProcessor
        )

        // HUD Canvas Overlay
        GestureHudCanvas(
            modifier = Modifier.fillMaxSize(),
            gestureFrame = gestureFrame
        )

        // Top-Left HUD Info Card
        HudCard(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(16.dp),
            connectionState = connectionState,
            gestureFrame = gestureFrame
        )

        // Top-Right Connect/Disconnect Button
        ConnectButton(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(16.dp),
            connectionState = connectionState,
            onConnectClick = { bleCarController.startScanAndConnect() },
            onDisconnectClick = { bleCarController.disconnect() }
        )
    }
}

@Composable
fun CameraPreviewView(
    modifier: Modifier = Modifier,
    handProcessor: HandGestureProcessor
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            PreviewView(ctx).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            }
        },
        update = { previewView ->
            val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
            cameraProviderFuture.addListener({
                val cameraProvider = cameraProviderFuture.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }

                val imageAnalysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also {
                        it.setAnalyzer(cameraExecutor, handProcessor)
                    }

                val cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA

                try {
                    cameraProvider.unbindAll()
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        cameraSelector,
                        preview,
                        imageAnalysis
                    )
                } catch (e: Exception) {
                    Log.e("CameraPreviewView", "Camera binding failed", e)
                }
            }, ContextCompat.getMainExecutor(context))
        }
    )
}

@Composable
fun GestureHudCanvas(
    modifier: Modifier = Modifier,
    gestureFrame: GestureFrame
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height

        // 1. Center Vertical Boundary Line (x = 0.5)
        drawLine(
            color = Color.White.copy(alpha = 0.4f),
            start = Offset(w / 2f, 0f),
            end = Offset(w / 2f, h),
            strokeWidth = 2.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 12f))
        )

        // 2. Right-Half Horizontal Steering Reference Line (y = 0.5)
        drawLine(
            color = Color.Cyan.copy(alpha = 0.5f),
            start = Offset(w / 2f, h / 2f),
            end = Offset(w, h / 2f),
            strokeWidth = 2.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(16f, 12f))
        )

        // Steering deadzone bounds (deadzone = 0.035f around 0.5f)
        val deadzoneUpperY = (0.5f - 0.035f) * h
        val deadzoneLowerY = (0.5f + 0.035f) * h
        val maxRangeUpperY = (0.5f - 0.15f) * h
        val maxRangeLowerY = (0.5f + 0.15f) * h

        // Deadzone boundary lines
        drawLine(
            color = Color.Gray.copy(alpha = 0.35f),
            start = Offset(w / 2f, deadzoneUpperY),
            end = Offset(w, deadzoneUpperY),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f))
        )
        drawLine(
            color = Color.Gray.copy(alpha = 0.35f),
            start = Offset(w / 2f, deadzoneLowerY),
            end = Offset(w, deadzoneLowerY),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f))
        )

        // Max range boundary lines
        drawLine(
            color = Color.Cyan.copy(alpha = 0.2f),
            start = Offset(w / 2f, maxRangeUpperY),
            end = Offset(w, maxRangeUpperY),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))
        )
        drawLine(
            color = Color.Cyan.copy(alpha = 0.2f),
            start = Offset(w / 2f, maxRangeLowerY),
            end = Offset(w, maxRangeLowerY),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))
        )

        // 3. Draw Detected Hand Skeletons & Keypoints
        for (hand in gestureFrame.hands) {
            val landmarks = hand.landmarks
            if (landmarks.size < 21) continue

            // Draw skeleton connections
            for (conn in HandGestureProcessor.HAND_CONNECTIONS) {
                val p1 = landmarks[conn.first]
                val p2 = landmarks[conn.second]
                drawLine(
                    color = Color(0xFF00E5FF).copy(alpha = 0.8f),
                    start = Offset(p1.x * w, p1.y * h),
                    end = Offset(p2.x * w, p2.y * h),
                    strokeWidth = 3.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            // Draw keypoint joints
            for (pt in landmarks) {
                drawCircle(
                    color = Color.Yellow,
                    radius = 4.dp.toPx(),
                    center = Offset(pt.x * w, pt.y * h)
                )
            }

            // Left Hand Special Line: Pinch connection (Thumb 4 -> Index 8)
            if (hand.isLeftHand && hand.pinchStart != null && hand.pinchEnd != null) {
                val lineStart = Offset(hand.pinchStart.x * w, hand.pinchStart.y * h)
                val lineEnd = Offset(hand.pinchEnd.x * w, hand.pinchEnd.y * h)
                val pinchColor = if (hand.gear == "R") Color(0xFFFF4500) else Color(0xFF00FF66)

                drawLine(
                    color = pinchColor,
                    start = lineStart,
                    end = lineEnd,
                    strokeWidth = 8.dp.toPx(),
                    cap = StrokeCap.Round
                )

                // Highlight pinch endpoints
                drawCircle(color = pinchColor, radius = 7.dp.toPx(), center = lineStart)
                drawCircle(color = pinchColor, radius = 7.dp.toPx(), center = lineEnd)
            }

            // Right Hand Special Indicator: Steering offset line from reference height (0.5h) to handY
            if (!hand.isLeftHand && hand.steerCenter != null) {
                val refX = hand.steerCenter.x * w
                val refY = h / 2f
                val currY = hand.steerCenter.y * h

                // Center reference point
                drawCircle(
                    color = Color.Cyan,
                    radius = 8.dp.toPx(),
                    center = Offset(refX, refY)
                )

                // Steering vector line
                val steerLineColor = if (gestureFrame.steer != 0.0f) Color.Yellow else Color.Cyan.copy(alpha = 0.6f)
                drawLine(
                    color = steerLineColor,
                    start = Offset(refX, refY),
                    end = Offset(refX, currY),
                    strokeWidth = 6.dp.toPx(),
                    cap = StrokeCap.Round
                )

                // Hand position point
                drawCircle(
                    color = steerLineColor,
                    radius = 9.dp.toPx(),
                    center = Offset(refX, currY)
                )
            }
        }
    }
}

@Composable
fun HudCard(
    modifier: Modifier = Modifier,
    connectionState: BleConnectionState,
    gestureFrame: GestureFrame
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = Color.Black.copy(alpha = 0.65f),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.2f))
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            gestureFrame.errorMessage?.let { error ->
                Text(
                    text = error,
                    color = Color.Red,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(bottom = 6.dp)
                )
            }

            val stateColor = when (connectionState) {
                BleConnectionState.CONNECTED -> Color(0xFF00FF66)
                BleConnectionState.CONNECTING, BleConnectionState.SCANNING -> Color(0xFFFFCC00)
                BleConnectionState.DISCONNECTED, BleConnectionState.DISCONNECTED_FAILED -> Color(0xFFFF3300)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "BLE: ",
                    color = Color.LightGray,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = connectionState.displayName,
                    color = stateColor,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            val gearColor = if (gestureFrame.gear == "R") Color(0xFFFF4500) else Color(0xFF00FF66)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "GEAR: ",
                    color = Color.LightGray,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = gestureFrame.gear,
                    color = gearColor,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Black
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            val throttleStr = String.format(Locale.US, "%+.2f", gestureFrame.throttle)
            val steerStr = String.format(Locale.US, "%+.2f", gestureFrame.steer)

            Text(
                text = "Throttle : $throttleStr",
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "Steer    : $steerStr",
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
fun ConnectButton(
    modifier: Modifier = Modifier,
    connectionState: BleConnectionState,
    onConnectClick: () -> Unit,
    onDisconnectClick: () -> Unit
) {
    val isConnectedOrConnecting = connectionState == BleConnectionState.CONNECTED ||
            connectionState == BleConnectionState.CONNECTING ||
            connectionState == BleConnectionState.SCANNING

    Button(
        onClick = {
            if (isConnectedOrConnecting) {
                onDisconnectClick()
            } else {
                onConnectClick()
            }
        },
        modifier = modifier,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (isConnectedOrConnecting) Color(0xFFCC3333) else Color(0xFF0088FF)
        ),
        shape = RoundedCornerShape(10.dp)
    ) {
        Text(
            text = when (connectionState) {
                BleConnectionState.CONNECTED -> "中斷 33PicoCar 連線"
                BleConnectionState.CONNECTING -> "連線中... (點擊取消)"
                BleConnectionState.SCANNING -> "掃描中... (點擊取消)"
                else -> "連接 33PicoCar"
            },
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp
        )
    }
}

@Composable
fun PermissionRequestUI(onRequestPermissions: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF121212)),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(32.dp)
        ) {
            Text(
                text = "需要相機與 BLE 藍牙權限",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "本 App 需要使用前鏡頭進行手勢控制，並透過 BLE 連接 33PicoCar 遙控車。",
                color = Color.LightGray,
                fontSize = 14.sp
            )
            Spacer(modifier = Modifier.height(24.dp))
            Button(
                onClick = onRequestPermissions,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0088FF))
            ) {
                Text(text = "授予權限", color = Color.White, fontWeight = FontWeight.Bold)
            }
        }
    }
}
