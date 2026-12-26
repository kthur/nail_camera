package com.example.nailnutri.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.nailnutri.viewmodel.MainViewModel
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: MainViewModel,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = androidx.compose.ui.platform.LocalContext.current

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            com.example.nailnutri.worker.NailCheckReminderWorker.schedule(context)
        }
    }
    val apiKey by viewModel.apiKey.collectAsStateWithLifecycle(initialValue = "")
    val isMockMode by viewModel.isMockMode.collectAsStateWithLifecycle(initialValue = true)
    val useGemma by viewModel.useGemma.collectAsStateWithLifecycle(initialValue = false)
    val useOnDeviceVision by viewModel.useOnDeviceVision.collectAsStateWithLifecycle(initialValue = false)
    val gemmaModelPath by viewModel.gemmaModelPath.collectAsStateWithLifecycle(initialValue = "/data/local/tmp/gemma.bin")
    val isDarkTheme by viewModel.isDarkTheme.collectAsStateWithLifecycle(initialValue = false)
    val useDynamicColor by viewModel.useDynamicColor.collectAsStateWithLifecycle(initialValue = false)
    val reminderEnabled by viewModel.reminderEnabled.collectAsStateWithLifecycle(initialValue = false)
    
    var inputKey by remember(apiKey) { mutableStateOf(apiKey) }
    var mockEnabled by remember(isMockMode) { mutableStateOf(isMockMode) }
    var modelPathInput by remember(gemmaModelPath) { mutableStateOf(gemmaModelPath) }
    var keyVisible by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testingConnection by remember { mutableStateOf(false) }
    var modelValidationResult by remember { mutableStateOf<String?>(null) }
    var isDownloading by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableStateOf(0f) }
    var downloadError by remember { mutableStateOf<String?>(null) }

    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("설정") },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로가기")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = modifier
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // Mode Section
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1.5f)) {
                            Text(
                                text = "데모 분석 모드 (Mock Mode)",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = "활성화 시 실제 카메라 촬영 대신 사전에 수집된 네일 샘플(흰반점, 세로줄 등)을 선택해 테스트해볼 수 있습니다. 에뮬레이터에서 유용합니다.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                        Switch(
                            checked = mockEnabled,
                            onCheckedChange = {
                                mockEnabled = it
                                coroutineScope.launch {
                                    viewModel.setMockMode(it)
                                    snackbarHostState.showSnackbar(
                                        if (it) "데모 모드가 활성화되었습니다." else "실제 API 분석 모드가 활성화되었습니다."
                                    )
                                }
                            }
                        )
                    }
                }
            }

            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "AI 분석 엔진 선택",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "손톱 진단에 사용할 추론 엔진을 설정합니다.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                    
                    Spacer(modifier = Modifier.height(4.dp))
                    
                    // Option 1: Cloud Gemini
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                coroutineScope.launch {
                                    viewModel.setUseGemma(false)
                                    viewModel.setUseOnDeviceVision(false)
                                    snackbarHostState.showSnackbar("클라우드 Gemini 분석 모드가 설정되었습니다.")
                                }
                            }
                            .padding(vertical = 8.dp)
                    ) {
                        RadioButton(
                            selected = !useGemma && !useOnDeviceVision,
                            onClick = {
                                coroutineScope.launch {
                                    viewModel.setUseGemma(false)
                                    viewModel.setUseOnDeviceVision(false)
                                    snackbarHostState.showSnackbar("클라우드 Gemini 분석 모드가 설정되었습니다.")
                                }
                            }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text("클라우드 Gemini API (멀티모달)", style = MaterialTheme.typography.bodyLarge)
                            Text("가장 정밀하고 정확한 영양 분석 (API 키 입력 필요)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                        }
                    }

                    // Option 2: On-Device TFLite (Visual)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                coroutineScope.launch {
                                    viewModel.setUseGemma(false)
                                    viewModel.setUseOnDeviceVision(true)
                                    snackbarHostState.showSnackbar("온디바이스 TFLite 비전 모드가 설정되었습니다.")
                                }
                            }
                            .padding(vertical = 8.dp)
                    ) {
                        RadioButton(
                            selected = !useGemma && useOnDeviceVision,
                            onClick = {
                                coroutineScope.launch {
                                    viewModel.setUseGemma(false)
                                    viewModel.setUseOnDeviceVision(true)
                                    snackbarHostState.showSnackbar("온디바이스 TFLite 비전 모드가 설정되었습니다.")
                                }
                            }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text("온디바이스 TFLite (경량 비전 모델)", style = MaterialTheme.typography.bodyLarge)
                            Text("오프라인 작동, 100% 로컬 이미지 분류 (Gemma-free)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                        }
                    }

                    // Option 3: On-Device Gemma (LLM)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                coroutineScope.launch {
                                    viewModel.setUseGemma(true)
                                    viewModel.setUseOnDeviceVision(false)
                                    snackbarHostState.showSnackbar("온디바이스 Gemma LLM 분석 모드가 설정되었습니다.")
                                }
                            }
                            .padding(vertical = 8.dp)
                    ) {
                        RadioButton(
                            selected = useGemma && !useOnDeviceVision,
                            onClick = {
                                coroutineScope.launch {
                                    viewModel.setUseGemma(true)
                                    viewModel.setUseOnDeviceVision(false)
                                    snackbarHostState.showSnackbar("온디바이스 Gemma LLM 분석 모드가 설정되었습니다.")
                                }
                            }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text("온디바이스 Gemma LLM (대용량 텍스트 모델)", style = MaterialTheme.typography.bodyLarge)
                            Text("오프라인 작동, Gemma 1.4GB 무거운 로컬 텍스트 모델 사용", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                        }
                    }
                }
            }

            if (!useGemma && !useOnDeviceVision) {
                // Gemini API Key Section
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text(
                            text = "Gemini API 설정",
                            style = MaterialTheme.typography.titleMedium
                        )

                        Text(
                            text = "손톱의 영양 분석(실시간 이미지 인식)을 위해 Google AI Studio의 Gemini API 키가 필요합니다.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                        )

                        OutlinedTextField(
                            value = inputKey,
                            onValueChange = { inputKey = it },
                            label = { Text("Gemini API Key") },
                            placeholder = { Text("AIzaSy...") },
                            singleLine = true,
                            visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { keyVisible = !keyVisible }) {
                                    Icon(
                                        imageVector = if (keyVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = "비밀번호 보이기 토글"
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    coroutineScope.launch {
                                        viewModel.setApiKey(inputKey)
                                        snackbarHostState.showSnackbar("API 키가 저장되었습니다.")
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Check, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("키 저장")
                            }

                            OutlinedButton(
                                onClick = {
                                    if (inputKey.isBlank()) {
                                        testResult = "API 키를 입력해주세요."
                                        return@OutlinedButton
                                    }
                                    testingConnection = true
                                    testResult = null
                                    coroutineScope.launch {
                                        try {
                                            val model = com.google.ai.client.generativeai.GenerativeModel(
                                                modelName = com.example.nailnutri.analysis.GeminiAnalyzer.DEFAULT_MODEL_NAME,
                                                apiKey = inputKey
                                            )
                                            val response = model.generateContent("Say 'Connection Successful' in Korean in 5 words.")
                                            testResult = response.text?.trim() ?: "응답이 비어있습니다."
                                        } catch (e: Exception) {
                                            testResult = "연결 실패: ${e.localizedMessage}"
                                        } finally {
                                            testingConnection = false
                                        }
                                    }
                                },
                                enabled = !testingConnection,
                                modifier = Modifier.weight(1f)
                            ) {
                                if (testingConnection) {
                                    CircularProgressIndicator(
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(20.dp)
                                    )
                                } else {
                                    Text("연결 테스트")
                                }
                            }
                        }

                        testResult?.let { result ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(
                                        if (result.contains("실패") || result.contains("입력")) 
                                            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.2f) 
                                        else 
                                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.2f),
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    .padding(12.dp)
                            ) {
                                Text(
                                    text = result,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (result.contains("실패") || result.contains("입력"))
                                        MaterialTheme.colorScheme.error
                                    else
                                        MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }

            if (!useGemma && useOnDeviceVision) {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text(
                            text = "온디바이스 비전 분석 모드",
                            style = MaterialTheme.typography.titleMedium
                        )

                        Text(
                            text = "Kagle 데이터셋으로 학습된 TFLite 모델을 우선 사용하며, 모델이 없으면 로컬 색상/질감 특징 분석으로 대체합니다.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                        )
                    }
                }
            }

            if (useGemma && !useOnDeviceVision) {
                // Gemma On-Device Section
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text(
                            text = "온디바이스 Gemma 모델 설정",
                            style = MaterialTheme.typography.titleMedium
                        )

                        Text(
                            text = "로컬 추론을 위해 Gemma 모델 파일(.bin)이 기기에 업로드되어 있어야 합니다. (추천: gemma-2b-it CPU/GPU)",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                        )

                        OutlinedTextField(
                            value = modelPathInput,
                            onValueChange = { modelPathInput = it },
                            label = { Text("Gemma 모델 로컬 경로") },
                            placeholder = { Text("/data/local/tmp/gemma.bin") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        // Downloader Section
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f)
                        )

                        Text(
                            text = "모델 파일 자동 다운로드",
                            style = MaterialTheme.typography.titleSmall
                        )

                        Text(
                            text = "Gemma 2B-it 모델(약 1.4GB)을 원격 서버로부터 앱 내부 저장소로 다운로드합니다. 대용량 파일이므로 Wi-Fi 연결을 권장합니다.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                        )

                        if (isDownloading) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                              ) {
                                LinearProgressIndicator(
                                    progress = { downloadProgress },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "모델 다운로드 중...",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    Text(
                                        text = String.format(java.util.Locale.US, "%.1f%%", downloadProgress * 100f),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                                    )
                                }
                            }
                        } else {
                            Button(
                                onClick = {
                                    isDownloading = true
                                    downloadProgress = 0f
                                    downloadError = null
                                    coroutineScope.launch {
                                        downloadGemmaModel(
                                            context = context,
                                            onProgress = { progress ->
                                                downloadProgress = progress
                                            },
                                            onComplete = { absolutePath ->
                                                isDownloading = false
                                                modelPathInput = absolutePath
                                                coroutineScope.launch {
                                                    viewModel.setGemmaModelPath(absolutePath)
                                                    snackbarHostState.showSnackbar("Gemma 모델 다운로드 및 경로 저장 완료!")
                                                }
                                            },
                                            onError = { errorMsg ->
                                                isDownloading = false
                                                downloadError = errorMsg
                                            }
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Gemma 모델 자동 다운로드 시작")
                            }
                        }

                        downloadError?.let { error ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(
                                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.2f),
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    .padding(12.dp)
                            ) {
                                Text(
                                    text = "다운로드 실패: $error",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f)
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    coroutineScope.launch {
                                        viewModel.setGemmaModelPath(modelPathInput)
                                        snackbarHostState.showSnackbar("Gemma 모델 경로가 저장되었습니다.")
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Check, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("경로 저장")
                            }

                            OutlinedButton(
                                onClick = {
                                    if (modelPathInput.isBlank()) {
                                        modelValidationResult = "경로를 먼저 입력해주세요."
                                        return@OutlinedButton
                                    }
                                    val file = java.io.File(modelPathInput)
                                    modelValidationResult = if (file.exists()) {
                                        val lengthGb = file.length().toDouble() / 1024.0 / 1024.0 / 1024.0
                                        "파일 확인 성공! 크기: " + String.format(java.util.Locale.US, "%.2f", lengthGb) + " GB"
                                    } else {
                                        "파일을 찾을 수 없습니다.\n입력 경로: " + file.absolutePath + "\n(참고: 'adb push gemma-2b-it-gpu.bin /data/local/tmp/gemma.bin' 명령으로 파일을 밀어 넣을 수 있습니다.)"
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("파일 검증")
                            }
                        }

                        modelValidationResult?.let { result ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(
                                        if (result.contains("성공")) 
                                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.2f) 
                                        else 
                                            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.2f),
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    .padding(12.dp)
                            ) {
                                Text(
                                    text = result,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (result.contains("성공"))
                                        MaterialTheme.colorScheme.primary
                                    else
                                        MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }

            // Info Card

            // Display Settings
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "화면 설정",
                        style = MaterialTheme.typography.titleMedium
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("다크 모드", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "어두운 배경의 테마를 사용합니다.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                        Switch(
                            checked = isDarkTheme,
                            onCheckedChange = { coroutineScope.launch { viewModel.setDarkTheme(it) } }
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("다이나믹 컬러 (Android 12+)", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "배경화면 기반의 색상 테마를 적용합니다.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                        Switch(
                            checked = useDynamicColor,
                            onCheckedChange = { coroutineScope.launch { viewModel.setUseDynamicColor(it) } }
                        )
                    }

                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f),
                        modifier = Modifier.padding(vertical = 4.dp)
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("3일 주기 알림", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "정기적인 손톱 분석을 위한 리마인더를 보냅니다.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                        Switch(
                            checked = reminderEnabled,
                            onCheckedChange = { enabled ->
                                coroutineScope.launch {
                                    viewModel.setReminderEnabled(enabled)
                                    if (enabled) {
                                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
                                            androidx.core.content.ContextCompat.checkSelfPermission(
                                                context, android.Manifest.permission.POST_NOTIFICATIONS
                                            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                                        ) {
                                            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                                        } else {
                                            com.example.nailnutri.worker.NailCheckReminderWorker.schedule(context)
                                        }
                                        snackbarHostState.showSnackbar("3일마다 알림이 전송됩니다.")
                                    } else {
                                        com.example.nailnutri.worker.NailCheckReminderWorker.cancel(context)
                                        snackbarHostState.showSnackbar("알림이 취소되었습니다.")
                                    }
                                }
                            }
                        )
                    }
                }
            }

            // Info Card
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        Icons.Default.Info, 
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Column {
                        Text(
                            text = "안내 및 의료 면책 조항",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = "본 어플리케이션은 손톱의 상태와 일반적인 영양소 결핍과의 연관 정보만을 제공합니다. 이는 의학적 자가진단이나 처방이 아니므로 자세한 건강 상담은 전문 의사나 영양사와 상의하십시오.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

private suspend fun downloadGemmaModel(
    context: android.content.Context,
    onProgress: (Float) -> Unit,
    onComplete: (String) -> Unit,
    onError: (String) -> Unit
) = withContext(Dispatchers.IO) {
    val targetFile = File(context.filesDir, "gemma.bin")
    // Public Hugging Face ungated mirror for Gemma-2b-it CPU-int4 model
    val urlString = "https://huggingface.co/ASahu16/gemma/resolve/main/gemma-2b-it-cpu-int4.bin"
    try {
        val url = URL(urlString)
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        connection.connect()

        if (connection.responseCode != HttpURLConnection.HTTP_OK) {
            throw Exception("서버 응답 오류 (HTTP ${connection.responseCode})")
        }

        val fileLength = connection.contentLengthLong

        connection.inputStream.use { input ->
            FileOutputStream(targetFile).use { output ->
                val data = ByteArray(16384) // 16KB buffer
                var total: Long = 0
                var count: Int

                while (input.read(data).also { count = it } != -1) {
                    total += count
                    if (fileLength > 0) {
                        onProgress(total.toFloat() / fileLength.toFloat())
                    }
                    output.write(data, 0, count)
                }

                output.flush()
            }
        }

        onComplete(targetFile.absolutePath)
    } catch (e: java.io.IOException) {
        if (targetFile.exists()) {
            targetFile.delete()
        }
        onError("네트워크 다운로드 실패: ${e.localizedMessage ?: "I/O Error"}")
    } catch (e: Exception) {
        if (targetFile.exists()) {
            targetFile.delete()
        }
        onError(e.localizedMessage ?: "다운로드 중 알 수 없는 오류 발생")
    }
}
