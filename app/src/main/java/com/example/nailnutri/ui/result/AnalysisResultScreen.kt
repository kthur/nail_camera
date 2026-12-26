package com.example.nailnutri.ui.result

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.nailnutri.R
import com.example.nailnutri.viewmodel.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.example.nailnutri.data.NailAnalysisResult
import com.example.nailnutri.data.NutrientId
import com.example.nailnutri.data.NutritionTaxonomy
import com.example.nailnutri.data.SeverityLevel
import com.example.nailnutri.theme.*
import com.example.nailnutri.ui.scan.ImageCaptureProcessor
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnalysisResultScreen(
    resultId: String,
    isNewScan: Boolean,
    viewModel: MainViewModel,
    onBackClick: () -> Unit,
    onNavigateToHome: () -> Unit,
    modifier: Modifier = Modifier
) {
    val historyList by viewModel.history.collectAsStateWithLifecycle()
    val result = remember(historyList, resultId) {
        historyList.find { it.id == resultId }
    }

    var selectedTab by remember { mutableIntStateOf(0) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(if (isNewScan) R.string.result_title_new else R.string.result_title_detail)) },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                actions = {
                    result?.let { r ->
                        val ctx = LocalContext.current
                        IconButton(onClick = { shareResult(ctx, r) }) {
                            Icon(Icons.Default.Share, contentDescription = stringResource(R.string.result_share))
                        }
                    }
                    IconButton(onClick = onNavigateToHome) {
                        Icon(Icons.Default.Home, contentDescription = stringResource(R.string.action_home))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        modifier = modifier
    ) { paddingValues ->
        if (result == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
                contentAlignment = Alignment.Center
            ) {
                Text("결과를 찾을 수 없습니다.")
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .verticalScroll(rememberScrollState())
            ) {
                // Top section: Image & summary
                ResultHeader(result = result)

                Spacer(modifier = Modifier.height(16.dp))

                // Chart Section (Interactive Level Graph)
                NutrientLevelChart(result = result)

                Spacer(modifier = Modifier.height(16.dp))

                // Tab Switcher
                PrimaryTabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = MaterialTheme.colorScheme.background,
                    modifier = Modifier.padding(horizontal = 16.dp)
                ) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = { Text(stringResource(R.string.result_tab_deficient, result.deficientNutrients.size), fontWeight = FontWeight.Bold) }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = { Text(stringResource(R.string.result_tab_sufficient, result.sufficientNutrients.size), fontWeight = FontWeight.Bold) }
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Tab Content
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                ) {
                    if (selectedTab == 0) {
                        DeficientTabContent(result = result)
                    } else {
                        SufficientTabContent(result = result)
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                // Overall advice & disclaimer
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    // Advice Card
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "종합 라이프스타일 처방",
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = result.overallAdvice,
                                style = MaterialTheme.typography.bodyMedium,
                                lineHeight = 20.sp
                            )
                        }
                    }

                    // Disclaimer Card
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.1f)),
                        modifier = Modifier.border(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.3f),
                            shape = RoundedCornerShape(16.dp)
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error
                            )
                            Column {
                                Text(
                                    text = stringResource(R.string.result_disclaimer_title),
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Text(
                                    text = stringResource(R.string.result_disclaimer_body),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                    modifier = Modifier.padding(top = 4.dp),
                                    lineHeight = 15.sp
                                )
                            }
                        }
                    }

                    // D1: On-device Personalization Feedback Card
                    var feedbackChoice by remember(result.id) {
                        mutableStateOf(viewModel.getFeedbackForResult(result.id))
                    }
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = stringResource(R.string.feedback_card_title),
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = stringResource(R.string.feedback_card_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                                modifier = Modifier.padding(top = 2.dp, bottom = 10.dp)
                            )
                            if (feedbackChoice == null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            feedbackChoice = true
                                            viewModel.submitFeedback(result.id, true)
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            Icons.Default.CheckCircle,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.feedback_btn_accurate))
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            feedbackChoice = false
                                            viewModel.submitFeedback(result.id, false)
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            Icons.Default.Warning,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.feedback_btn_inaccurate))
                                    }
                                }
                            } else {
                                Text(
                                    text = stringResource(
                                        if (feedbackChoice == true) R.string.feedback_thanks_accurate
                                        else R.string.feedback_thanks_inaccurate
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Button(
                        onClick = onNavigateToHome,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.result_go_home))
                    }

                    Spacer(modifier = Modifier.height(30.dp))
                }
            }
        }
    }
}

fun shareResult(context: Context, result: NailAnalysisResult) {
    val sb = StringBuilder()
    sb.appendLine("🔬 NailNutri 손톱 영양 분석 결과")
    sb.appendLine("촬영일시: ${result.date}")
    sb.appendLine()

    if (result.symptoms.isNotEmpty()) {
        sb.appendLine("📋 감지된 증상:")
        result.symptoms.forEach { sb.appendLine("  • $it") }
        sb.appendLine()
    }

    if (result.deficientNutrients.isNotEmpty()) {
        sb.appendLine("⚠️ 결핍 영양소:")
        result.deficientNutrients.forEach { nutrient ->
            val severity = NutritionTaxonomy.severityLabelKo(nutrient.severity)
            sb.appendLine("  • ${nutrient.name} [$severity]")
            sb.appendLine("    ${nutrient.symptomExplanation}")
            if (nutrient.recommendedFoods.isNotEmpty()) {
                sb.appendLine("    추천 식품: ${nutrient.recommendedFoods.joinToString(", ")}")
            }
        }
        sb.appendLine()
    }

    sb.appendLine("💡 종합 라이프스타일 처방:")
    sb.appendLine(result.overallAdvice)
    sb.appendLine()
    sb.appendLine("※ 본 결과는 AI 이미지 분석 정보이며, 의학적 진단이 아닙니다.")

    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, sb.toString())
    }
    context.startActivity(Intent.createChooser(intent, "결과 공유"))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResultHeader(result: NailAnalysisResult) {
    val context = LocalContext.current
    
    // Check if the imagePath is a demo mode image or a local file
    val isDemo = result.imagePath.startsWith("demo_")

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(240.dp)
            .background(Slate900)
    ) {
        if (isDemo) {
            // Stylized demo box with gradient background
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                NutriTeal.copy(alpha = 0.6f),
                                Slate900
                            )
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Surface(
                        color = Color.White.copy(alpha = 0.2f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.padding(8.dp)
                    ) {
                        Text(
                            text = "DEMO SAMPLE",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    Text(
                        text = result.symptoms.firstOrNull() ?: "알 수 없는 증상",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = "스캔 일자: ${result.date}",
                        color = Color.White.copy(alpha = 0.6f),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        } else {
            // Render captured local image file
            val file = File(result.imagePath)
            if (file.exists()) {
                val bitmap by produceState<android.graphics.Bitmap?>(initialValue = null, result.imagePath) {
                    value = withContext(Dispatchers.IO) {
                        ImageCaptureProcessor.decodeRotatedAndDownsampled(file.absolutePath, targetMaxDim = 1280)
                    }
                }
                bitmap?.let { b ->
                    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                        val widthPx = constraints.maxWidth.toFloat()
                        val heightPx = constraints.maxHeight.toFloat()

                        // Match ContentScale.Crop transform so SymptomRegion boxes stay aligned with pixels
                        val imgW = b.width.toFloat().coerceAtLeast(1f)
                        val imgH = b.height.toFloat().coerceAtLeast(1f)
                        val scale = maxOf(widthPx / imgW, heightPx / imgH)
                        val drawnW = imgW * scale
                        val drawnH = imgH * scale
                        val offsetX = (widthPx - drawnW) / 2f
                        val offsetY = (heightPx - drawnH) / 2f
                        val density = androidx.compose.ui.platform.LocalDensity.current
                        
                        Image(
                            bitmap = b.asImageBitmap(),
                            contentDescription = "Captured nail",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                        
                        // Canvas to draw localized symptom regions
                        androidx.compose.foundation.Canvas(modifier = Modifier.fillMaxSize()) {
                            result.symptomRegions.forEach { region ->
                                val left = (offsetX + region.xMin * drawnW).coerceIn(0f, widthPx)
                                val top = (offsetY + region.yMin * drawnH).coerceIn(0f, heightPx)
                                val right = (offsetX + region.xMax * drawnW).coerceIn(left + 4f, widthPx)
                                val bottom = (offsetY + region.yMax * drawnH).coerceIn(top + 4f, heightPx)
                                
                                drawRect(
                                    color = Color(0xFFFF5252),
                                    topLeft = androidx.compose.ui.geometry.Offset(left, top),
                                    size = androidx.compose.ui.geometry.Size(right - left, bottom - top),
                                    style = androidx.compose.ui.graphics.drawscope.Stroke(
                                        width = 2.5.dp.toPx(),
                                        pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(
                                            floatArrayOf(15f, 10f), 0f
                                        )
                                    )
                                )
                            }
                        }
                        
                        // Absolute text badges for each region
                        result.symptomRegions.forEach { region ->
                            val leftPx = (offsetX + region.xMin * drawnW).coerceIn(4f, (widthPx - 60f).coerceAtLeast(4f))
                            val topPx = (offsetY + region.yMin * drawnH).coerceIn(0f, heightPx)
                            val leftDp = with(density) { leftPx.toDp() }
                            val topDp = (with(density) { topPx.toDp() }) - 24.dp
                            
                            val displayLabel = when (region.label) {
                                "white_spots_region_1" -> "아연 결핍성 흰 반점 의심 영역"
                                "white_spots_region_2" -> "네일 판 내 백색 반점 지점"
                                "vertical_ridges_region" -> "세로 홈/요철 시작 부위"
                                "nail_pitting_region" -> "손톱 미세 함몰 의심 부위"
                                "spoon_nails_region_1" -> "중앙 요함 및 숟가락형 변형 영역"
                                "spoon_nails_region_2" -> "손톱 판 가장자리 들뜸 의심 지점"
                                "pale_nail_bed_region" -> "창백한 네일베드 / 저혈색 영역"
                                "cyanosis_region" -> "청색/저혈색 의심 영역"
                                "brittle_region" -> "손톱 끝 갈라짐 및 깨짐 취약 부위"
                                "beaus_lines_region" -> "보우선 (가로 홈)"
                                "lunula_abnormality_region" -> "반월 이상/소실"
                                "onychomycosis_region_1" -> "진균 감염성 변색 및 박리 의심 영역"
                                "onychomycosis_region_2" -> "가장자리 황태/비후 의심 지점"
                                "melanonychia_region" -> "멜라닌 색소 과다 침착 세로 띠"
                                "acral_melanoma_region" -> "피부과 확인 필요 색소 병변"
                                "onycholysis_region" -> "조갑박리증(들뜸) 의심 영역"
                                "terrys_nail_region" -> "테리 손톱(근위부 창백) 의심 영역"
                                else -> region.label
                            }
                            
                            Box(
                                modifier = Modifier
                                    .offset(
                                        x = leftDp,
                                        y = topDp.coerceAtLeast(4.dp)
                                    )
                                    .background(Color(0xFFFF5252), RoundedCornerShape(4.dp))
                                    .border(1.dp, Color.White.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = displayLabel,
                                    color = Color.White,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text("이미지를 로드할 수 없습니다.", color = Color.White)
                }
            }
            // Scrim overlay at the bottom
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.8f))
                        )
                    )
            )
            // Title overlay
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(16.dp)
            ) {
                Text(
                    text = result.symptoms.joinToString(),
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.titleLarge
                )
                Text(
                    text = "촬영일시: ${result.date}",
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        // B4: AI Confidence badge
        result.confidence?.let { conf ->
            val pct = (conf * 100).toInt().coerceIn(0, 100)
            val badgeColor = when {
                pct >= 70 -> Color(0xFF10B981)
                pct >= 50 -> Color(0xFFF59E0B)
                else -> Color(0xFFEF4444)
            }
            Surface(
                color = badgeColor.copy(alpha = 0.9f),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
            ) {
                Text(
                    text = stringResource(R.string.result_confidence_badge, pct),
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }
    }
}

@Composable
fun NutrientLevelChart(result: NailAnalysisResult) {
    // Generate nutrient prediction levels based on results for graphic display
    val keyNutrients = listOf(
        NutrientId.ZINC to "Zinc (아연)",
        NutrientId.IRON to "Iron (철분)",
        NutrientId.BIOTIN to "Biotin (비오틴)",
        NutrientId.CALCIUM to "Calcium (칼슘)"
    )
    val levels = remember(result) {
        keyNutrients.map { (id, label) ->
            // Match both Korean and English names and unify "High"/"Severe" severities
            val def = result.deficientNutrients.find { NutritionTaxonomy.matchesNutrient(it.name, id) }
            val level = if (def != null) {
                when (NutritionTaxonomy.parseSeverity(def.severity)) {
                    SeverityLevel.SEVERE -> 25
                    SeverityLevel.MODERATE -> 55
                    SeverityLevel.MILD -> 62
                    SeverityLevel.NONE -> 75
                }
            } else {
                val suf = result.sufficientNutrients.find { NutritionTaxonomy.matchesNutrient(it.name, id) }
                if (suf != null) 85 else 70
            }
            label to level
        }
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "영양 성분 예측 지표 (Estimated Levels)",
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
            )
            Spacer(modifier = Modifier.height(14.dp))

            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                levels.forEach { (name, level) ->
                    val color = when {
                        level <= 30 -> NutriCoral
                        level <= 60 -> NutriAmber
                        else -> NutriGreen
                    }
                    val statusText = when {
                        level <= 30 -> "결핍 의심"
                        level <= 60 -> "보충 필요"
                        else -> "양호"
                    }

                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = name,
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = statusText,
                                    color = color,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp
                                )
                                Text(
                                    text = "$level%",
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                    fontSize = 11.sp
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        // Bar
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .background(
                                    MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(4.dp)
                                )
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(fraction = level / 100f)
                                    .background(color, shape = RoundedCornerShape(4.dp))
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun DeficientTabContent(result: NailAnalysisResult) {
    if (result.deficientNutrients.isEmpty()) {
        Card(
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Default.CheckCircle, 
                    contentDescription = null,
                    tint = NutriGreen,
                    modifier = Modifier.size(36.dp)
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "결핍 우려 영양소가 발견되지 않았습니다.",
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            result.deficientNutrients.forEach { nutrient ->
                val sev = NutritionTaxonomy.parseSeverity(nutrient.severity)
                val tintColor = if (sev == SeverityLevel.SEVERE) NutriCoral else NutriAmber
                val severityLabel = NutritionTaxonomy.severityLabelKo(nutrient.severity)

                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            width = 1.5.dp,
                            color = tintColor.copy(alpha = 0.4f),
                            shape = RoundedCornerShape(16.dp)
                        )
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = nutrient.name,
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.titleMedium
                            )
                            Surface(
                                color = tintColor,
                                contentColor = Color.White,
                                shape = RoundedCornerShape(4.dp)
                            ) {
                                Text(
                                    text = severityLabel,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        Text(
                            text = nutrient.symptomExplanation,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                            lineHeight = 18.sp
                        )

                        Spacer(modifier = Modifier.height(14.dp))
                        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                        Spacer(modifier = Modifier.height(10.dp))

                        // Recommended foods Section
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Restaurant,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "추천 권장 식품",
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            nutrient.recommendedFoods.forEach { food ->
                                Surface(
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f),
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        text = food,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SufficientTabContent(result: NailAnalysisResult) {
    if (result.sufficientNutrients.isEmpty()) {
        Card(
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(
                modifier = Modifier.padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("충분 또는 분석 보류 상태입니다.")
            }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            result.sufficientNutrients.forEach { nutrient ->
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = NutriGreen,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = nutrient.name,
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.titleMedium
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        Text(
                            text = nutrient.symptomExplanation,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                            lineHeight = 18.sp
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        Text(
                            text = "역할: ${nutrient.role}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                        )
                    }
                }
            }
        }
    }
}
