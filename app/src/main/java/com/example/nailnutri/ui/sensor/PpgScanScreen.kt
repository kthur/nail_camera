package com.example.nailnutri.ui.sensor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import kotlinx.coroutines.Dispatchers
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.example.nailnutri.analysis.PPGAnalyzer
import com.example.nailnutri.data.DataRepository
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@OptIn(ExperimentalMaterial3Api::class)
@ExperimentalGetImage
@Composable
fun PpgScanScreen(
    repository: DataRepository,
    onBackClick: () -> Unit,
    onAnalysisComplete: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var cameraInstance by remember { mutableStateOf<Camera?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            try {
                cameraInstance?.cameraControl?.enableTorch(false)
            } catch (e: Exception) {}
        }
    }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        hasCameraPermission = isGranted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    var isMeasuring by remember { mutableStateOf(false) }
    var isFingerDetected by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }

    val waveformPoints = remember { mutableStateListOf<Float>() }
    val redBuffer = remember { mutableListOf<Double>() }
    val timestampBuffer = remember { mutableListOf<Long>() }

    val cameraExecutor: ExecutorService = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(Unit) {
        onDispose {
            cameraExecutor.shutdown()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("실시간 PPG 혈류 진단", fontWeight = FontWeight.Bold, color = Color.White) },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(imageVector = Icons.Default.ArrowBack, contentDescription = "뒤로", tint = Color.White)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
            )
        },
        modifier = modifier
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0F172A))
                .padding(paddingValues)
        ) {
            if (!hasCameraPermission) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "카메라 권한 필요",
                        color = Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "손가락의 펄스 맥동 혈관 변화(PPG)를 감지하기 위해 후면 카메라 권한이 필요합니다.",
                        color = Color.White.copy(alpha = 0.7f),
                        fontSize = 14.sp,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(30.dp))
                    Button(
                        onClick = {
                            permissionLauncher.launch(Manifest.permission.CAMERA)
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF34D399))
                    ) {
                        Text("카메라 권한 허용하기", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            }
                            context.startActivity(intent)
                        },
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("설정 앱으로 이동하여 직접 권한 허용", color = Color.White)
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(1.dp)
                        .clip(CircleShape)
                ) {
                    AndroidView(
                        factory = { ctx ->
                            val previewView = PreviewView(ctx)
                            val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                            cameraProviderFuture.addListener({
                                val cameraProvider = cameraProviderFuture.get()
                                val preview = Preview.Builder().build().also {
                                    it.setSurfaceProvider(previewView.surfaceProvider)
                                }
                                
                                val imageAnalysis = ImageAnalysis.Builder()
                                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                    .build()
                                    
                                var cachedBytes: ByteArray? = null
                                var measureStartTimestampMs: Long? = null
                                var missedFrames = 0
                                val targetDurationMs = 30_000L

                                imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                                    try {
                                        val plane = imageProxy.planes.firstOrNull()
                                        if (plane != null) {
                                            val buffer = plane.buffer
                                            buffer.rewind()
                                            val remaining = buffer.remaining()
                                            var localBytes = cachedBytes
                                            if (localBytes == null || localBytes.size != remaining) {
                                                localBytes = ByteArray(remaining)
                                                cachedBytes = localBytes
                                            }
                                            buffer.get(localBytes, 0, remaining)

                                            val width = imageProxy.width
                                            val height = imageProxy.height
                                            val rowStride = plane.rowStride
                                            val pixelStride = plane.pixelStride.coerceAtLeast(4)

                                            // Sample center ROI (25%..75%) honoring rowStride & pixelStride
                                            // (fixes historical unaligned byte-step reading G/B/A as R/G/B)
                                            val xStart = (width * 0.25).toInt()
                                            val xEnd = (width * 0.75).toInt()
                                            val yStart = (height * 0.25).toInt()
                                            val yEnd = (height * 0.75).toInt()
                                            val xStep = ((xEnd - xStart) / 16).coerceAtLeast(1)
                                            val yStep = ((yEnd - yStart) / 16).coerceAtLeast(1)

                                            var rSum = 0.0; var gSum = 0.0; var bSum = 0.0
                                            var count = 0
                                            var y = yStart
                                            while (y < yEnd) {
                                                var x = xStart
                                                while (x < xEnd) {
                                                    val offset = y * rowStride + x * pixelStride
                                                    if (offset + 2 < remaining) {
                                                        rSum += localBytes[offset].toInt() and 0xFF
                                                        gSum += localBytes[offset + 1].toInt() and 0xFF
                                                        bSum += localBytes[offset + 2].toInt() and 0xFF
                                                        count++
                                                    }
                                                    x += xStep
                                                }
                                                y += yStep
                                            }

                                            val avgR = if (count > 0) rSum / count else 0.0
                                            val avgG = if (count > 0) gSum / count else 0.0
                                            val avgB = if (count > 0) bSum / count else 0.0

                                            // Ratio-based finger detection adapts across torch intensity and skin tones
                                            val rgRatio = avgR / (avgG + 1.0)
                                            val rbRatio = avgR / (avgB + 1.0)
                                            val fingerPresent = (avgR > 120 && rgRatio > 1.7 && rbRatio > 1.8 && avgG < 140) ||
                                                (avgR > 200 && avgG < 65 && avgB < 65)

                                            // Hardware monotonic sensor timestamp in ms (avoids Main-thread scheduling jitter)
                                            val captureTimestampMs = imageProxy.imageInfo.timestamp / 1_000_000L

                                            scope.launch(Dispatchers.Main) {
                                                isFingerDetected = fingerPresent

                                                if (!isMeasuring) {
                                                    measureStartTimestampMs = null
                                                    missedFrames = 0
                                                    return@launch
                                                }

                                                if (!fingerPresent) {
                                                    missedFrames++
                                                    // Reset measurement if contact is lost for >~0.5s to prevent discontinuous RR gaps
                                                    if (missedFrames >= 15) {
                                                        measureStartTimestampMs = null
                                                        missedFrames = 0
                                                        progress = 0f
                                                        redBuffer.clear()
                                                        timestampBuffer.clear()
                                                        waveformPoints.clear()
                                                    }
                                                    return@launch
                                                }

                                                missedFrames = 0
                                                val startTs = measureStartTimestampMs ?: captureTimestampMs.also {
                                                    measureStartTimestampMs = it
                                                }
                                                // Normalized chromaticity reduces auto-exposure drift while keeping pulsatile signal
                                                val sumRgb = avgR + avgG + avgB + 1e-5
                                                val signal = (avgR / sumRgb) * 255.0 - (avgG / sumRgb) * 180.0
                                                redBuffer.add(signal)
                                                timestampBuffer.add(captureTimestampMs)

                                                waveformPoints.add(signal.toFloat())
                                                if (waveformPoints.size > 100) {
                                                    waveformPoints.removeAt(0)
                                                }

                                                val elapsed = (captureTimestampMs - startTs).coerceAtLeast(0L)
                                                progress = (elapsed.toFloat() / targetDurationMs).coerceIn(0f, 1f)
                                                if (elapsed >= targetDurationMs) {
                                                    isMeasuring = false
                                                    measureStartTimestampMs = null

                                                    val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                                        vibrator?.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE))
                                                    } else {
                                                        @Suppress("DEPRECATION")
                                                        vibrator?.vibrate(120)
                                                    }

                                                    val samplesCopy = redBuffer.toDoubleArray()
                                                    val tsCopy = timestampBuffer.toLongArray()
                                                    scope.launch {
                                                        val res = PPGAnalyzer.analyzePPG(samplesCopy, tsCopy, "ppg_heart_pulse.png")
                                                        repository.saveResult(res)
                                                        onAnalysisComplete(res.id)
                                                    }
                                                }
                                            }
                                        }
                                    } finally {
                                        imageProxy.close()
                                    }
                                }
                                
                                val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
                                try {
                                    cameraProvider.unbindAll()
                                    val cam = cameraProvider.bindToLifecycle(
                                        lifecycleOwner,
                                        cameraSelector,
                                        preview,
                                        imageAnalysis
                                    )
                                    cameraInstance = cam
                                    cam.cameraControl.enableTorch(true)
                                } catch (e: Exception) {
                                    e.printStackTrace()
                                }
                            }, ContextCompat.getMainExecutor(ctx))
                            
                            previewView
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = if (isFingerDetected) "지속적으로 손가락을 대주세요" else "후면 카메라와 플래시 렌즈에\n검지 손가락 끝을 밀착해 대주세요",
                        color = if (isFingerDetected) Color(0xFF34D399) else Color(0xFF94A3B8),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.padding(bottom = 30.dp)
                    )

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B))
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            if (waveformPoints.size > 2) {
                                Canvas(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                                    val w = size.width
                                    val h = size.height
                                    val path = Path()
                                    
                                    val minVal = waveformPoints.min()
                                    val maxVal = waveformPoints.max()
                                    val range = (maxVal - minVal).coerceAtLeast(1f)
                                    
                                    val stepX = w / (waveformPoints.size - 1)
                                    
                                    val yStart = h - ((waveformPoints[0] - minVal) / range) * h
                                    path.moveTo(0f, yStart)
                                    
                                    for (i in 1 until waveformPoints.size) {
                                        val x = i * stepX
                                        val y = h - ((waveformPoints[i] - minVal) / range) * h
                                        path.lineTo(x, y)
                                    }
                                    
                                    drawPath(
                                        path = path,
                                        color = Color(0xFF34D399),
                                        style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                                    )
                                }
                            } else {
                                Text(
                                    text = "혈류 파형 측정 준비 중...",
                                    color = Color.White.copy(alpha = 0.5f),
                                    fontSize = 13.sp,
                                    modifier = Modifier.align(Alignment.Center)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(30.dp))

                    if (isMeasuring) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = Color(0xFF34D399),
                            trackColor = Color.White.copy(alpha = 0.2f)
                        )
                        Text(
                            text = "영양 분석 진행도: ${(progress * 100).toInt()}%",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 13.sp,
                            modifier = Modifier.padding(top = 10.dp)
                        )
                    } else {
                        Button(
                            onClick = {
                                if (isFingerDetected) {
                                    isMeasuring = true
                                    progress = 0f
                                    redBuffer.clear()
                                    timestampBuffer.clear()
                                    waveformPoints.clear()
                                }
                            },
                            enabled = isFingerDetected,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF34D399))
                        ) {
                            Text(
                                text = if (isFingerDetected) "측정 시작하기" else "손가락 접촉 대기 중",
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
