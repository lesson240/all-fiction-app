@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.allfiction.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.allfiction.app.assets.AssetLibrary
import com.allfiction.app.core.AppSettings
import com.allfiction.app.core.AudioCaptureMode
import com.allfiction.app.core.PermissionStatus
import com.allfiction.app.core.RecordingQuality
import com.allfiction.app.core.SensitivityPreset
import com.allfiction.app.core.TikTokMode
import com.allfiction.app.creative.AudioMixConfig
import com.allfiction.app.creative.CharacterWorldConfig
import com.allfiction.app.creative.VoiceProfiles
import com.allfiction.app.data.ClipEntity
import com.allfiction.app.data.ClipState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import com.allfiction.app.data.fileName

// ───────────────────────── 화면에 넘겨주는 상태 · 동작 ─────────────────────────

/** 캡처 서비스 상태 */
data class CaptureStatusView(
    val running: Boolean = false,
    val gameForeground: Boolean = false,
    val headline: String = "대기 중",
    val detail: String = "‘매치 준비’를 누르고 화면 공유를 한 번 허용하면, 그 뒤로는 손댈 필요가 없어요.",
    val levelDb: Float = -120f,
    val baselineDb: Float = -120f,
    val markersThisMatch: Int = 0,
    val elapsedSec: Long = 0,
    val error: String? = null,
)

/** 외부 연동 상태 (3단계) */
data class IntegrationStatusView(
    val youtubeConnected: Boolean = false,
    val youtubeMessage: String? = null,
    val userCode: String? = null,
    val verificationUrl: String? = null,
    val trendMessage: String? = null,
    val pipelineMessage: String? = null,
    val tiktokConnected: Boolean = false,
    val tiktokMessage: String? = null,
)

/** 화면에서 누르는 버튼들. 구현은 MainActivity 가 맡습니다. */
interface ControlActions {
    fun requestRuntimePermissions()
    fun requestBatteryExemption()
    fun openUsageAccess()
    fun importAssets()
    fun startCapture()
    fun stopCapture()
    fun launchWildRift()
    fun testRenderLatest()
    fun testRenderFromGallery()
    fun previewVoice()
    fun retryFailed()
    fun connectYouTube()
    fun disconnectYouTube()
    fun syncTrends()
    fun runPipelineNow()
    // 목소리 수집 · 웹앱 연동
    fun startVoiceCollect()
    /** FLO 앱 소리만 녹음 */
    fun startFloCollect()
    // 음색 · 보이스 확인
    fun downloadTimbreModel()
    fun setTimbreEnabled(on: Boolean)
    /** 예문 [index] 를 지금 보이스로 읽기. [withTimbre]=false 면 음색 없이 기본 TTS 로 비교 */
    fun playVoiceSample(index: Int, withTimbre: Boolean, radio: Boolean)
    fun stopVoiceSample()
    fun stopVoiceCollect()
    fun importVoiceFiles()
    fun syncWebApp()
    fun exportCollected()
    /** 원본 + 레시피로 다시 렌더 */
    fun rerender(clip: ClipEntity, sameRecipe: Boolean)
    // TikTok
    fun connectTikTok()
    fun disconnectTikTok()
    fun shareToTikTok(clip: ClipEntity)
    // 앱 업데이트 (GitHub Releases)
    fun checkUpdate()
    fun installUpdate()
}

/** 수집 탭 상태 */
data class CollectStatusView(
    val voiceRunning: Boolean = false,
    val voiceElapsedSec: Int = 0,
    val voiceSavedSec: Int = 0,
    val voiceLevelDb: Float = -90f,
    val voiceWarning: String? = null,
    val voiceMessage: String? = null,
    val pendingVoiceFiles: Int = 0,
    val pendingFrames: Int = 0,
    val syncReady: Boolean = false,
    val syncName: String = "Google 드라이브",
    val voiceProfileName: String? = null,
    val characterName: String? = null,
    val syncMessage: String? = null,
    // 음색 (웹앱에서 본인·동의한 녹음으로 만든 것)
    val timbreName: String? = null,
    val timbreModelReady: Boolean = false,
    val timbreModelMb: Int = 33,
    val timbreDownloadPct: Int = -1,
    val timbreEnabled: Boolean = true,
    val timbreMessage: String? = null,
    /** 보이스 확인 창에서 지금 읽는 예문 번호 (-1 = 없음) */
    val samplePlaying: Int = -1,
)

data class ControlScreenState(
    val settings: AppSettings,
    val permissions: PermissionStatus,
    val assets: AssetLibrary.Summary,
    val capture: CaptureStatusView,
    val integration: IntegrationStatusView,
    val clips: List<ClipEntity>,
    val stateCounts: Map<ClipState, Int>,
    val collect: CollectStatusView = CollectStatusView(),
    val home: HomeStatusView = HomeStatusView(),
)

/** 홈 탭 요약 */
data class HomeStatusView(
    val versionName: String = "",
    val uploadedToday: Int = 0,
    val batteryTempC: Int = 0,
    val thermalLabel: String = "정상",
    val renderWaitReason: String? = null,
    val rawClipsMb: Int = 0,
    val freeSpaceGb: Float = 0f,
    val driveConnected: Boolean = false,
    val geminiSet: Boolean = false,
    val tiktokLabel: String = "안 함",
    val updateRepo: String = "",
    val updateChecking: Boolean = false,
    val updateAvailable: Boolean = false,
    val updateLatest: String? = null,
    val updateProgress: Int = -1,
    val updateMessage: String? = null,
)

// ───────────────────────── 루트 ─────────────────────────

@Composable
fun OnboardingAndControlScreen(
    state: ControlScreenState,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    actions: ControlActions,
) {
    if (!state.settings.onboardingDone) {
        OnboardingScreen(state, onSettingsChange, actions)
    } else {
        ControlScreen(state, onSettingsChange, actions)
    }
}

// ───────────────────────── 온보딩 ─────────────────────────

@Composable
private fun OnboardingScreen(
    state: ControlScreenState,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    actions: ControlActions,
) {
    val p = state.permissions
    LazyColumn(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Header("처음 한 번만 설정하면 돼요") }
        item {
            SectionCard("1. 권한 4종") {
                PermissionRow(
                    "① 화면 캡처", true,
                    "판을 시작할 때마다 한 번 ‘전체 화면 공유’를 허용합니다 (Android 14+ 규칙). 게임 중에는 손댈 필요가 없어요.",
                    actionLabel = null, onAction = {},
                )
                PermissionRow(
                    "② 내부 오디오 캡처", p.recordAudio,
                    "게임 소리로 하이라이트 순간을 찾기 위해 필요해요.",
                    "허용", actions::requestRuntimePermissions,
                )
                PermissionRow(
                    "③ 알림", p.notifications,
                    "캡처·렌더·업로드 진행 상황을 알림으로 보여줘요.",
                    "허용", actions::requestRuntimePermissions,
                )
                PermissionRow(
                    "④ 배터리 최적화 제외", p.batteryExempt,
                    "게임 중·게임 후 작업이 시스템에 의해 멈추지 않게 해요.",
                    "설정", actions::requestBatteryExemption,
                )
                PermissionRow(
                    "＋ 사용 정보 접근", p.usageAccess,
                    "와일드 리프트가 화면에 떠 있을 때만 녹화하기 위해 필요해요. 목록에서 ALL Fiction 을 찾아 켜 주세요.",
                    "설정 열기", actions::openUsageAccess,
                )
                CheckRow("와일드 리프트 설치됨", p.wildRiftInstalled)
            }
        }
        item { AssetCard(state.assets, actions) }
        item { WorldPresetCard(state.settings.world) { w -> onSettingsChange { it.copy(world = w) } } }
        item {
            Button(
                onClick = { onSettingsChange { it.copy(onboardingDone = true) } },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(if (p.allReady) "시작하기" else "나중에 마저 하고 시작하기") }
            if (!p.allReady) {
                Text(
                    "빠진 권한은 ‘제어’ 탭에서 언제든 다시 설정할 수 있어요.",
                    color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp),
                )
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

// ───────────────────────── 제어 화면 (탭 4개) ─────────────────────────

private val tabs = listOf("홈", "제어", "창작 설정", "클립", "수집", "연동")

@Composable
private fun ControlScreen(
    state: ControlScreenState,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    actions: ControlActions,
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("ALL Fiction", color = Cyan, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Text(" v${state.home.versionName}", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            Spacer(Modifier.weight(1f))
            Text(if (state.capture.running) "● 캡처 중" else "○ 대기", color = if (state.capture.running) Good else Muted)
        }
        PrimaryScrollableTabRow(selectedTabIndex = tab, edgePadding = 8.dp) {
            tabs.forEachIndexed { i, t ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) })
            }
        }
        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { Spacer(Modifier.height(4.dp)) }
            when (tab) {
                0 -> homeTab(state, onSettingsChange, actions) { tab = it }
                1 -> controlTab(state, onSettingsChange, actions)
                2 -> creativeTab(state, onSettingsChange, actions)
                3 -> clipsTab(state, onSettingsChange, actions)
                4 -> collectTab(state, onSettingsChange, actions)
                else -> integrationTab(state, onSettingsChange, actions)
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.controlTab(
    state: ControlScreenState,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    actions: ControlActions,
) {
    val s = state.settings
    item { CaptureCard(state.capture, actions) }
    if (!state.permissions.allReady) {
        item {
            SectionCard("권한 확인") {
                val p = state.permissions
                PermissionRow("내부 오디오 · 알림", p.recordAudio && p.notifications, null, "허용", actions::requestRuntimePermissions)
                PermissionRow("배터리 최적화 제외", p.batteryExempt, null, "설정", actions::requestBatteryExemption)
                PermissionRow("사용 정보 접근", p.usageAccess, "없으면 화면에 무엇이 떠 있든 계속 녹화합니다.", "설정 열기", actions::openUsageAccess)
            }
        }
    }
    item {
        SectionCard("피크 감도") {
            ChipRow(SensitivityPreset.entries, s.sensitivity, { "${it.label} (+${it.riseDb.roundToInt()}dB)" }) { v ->
                onSettingsChange { it.copy(sensitivity = v) }
            }
            Text("배경 소리(이동 평균)보다 이만큼 커질 때 하이라이트로 표시해요. ${s.sensitivity.description}", color = Muted, fontSize = 12.sp)
            LabeledSlider(
                "쿨다운", s.cooldownSec.toFloat(), 10f..60f, "${s.cooldownSec}초", steps = 9,
            ) { v -> onSettingsChange { it.copy(cooldownSec = v.roundToInt()) } }
            Text("쿨다운 안에 또 튀면 새 클립을 만들지 않고 기존 클립의 강도만 올려요.", color = Muted, fontSize = 12.sp)
            LabeledSlider(
                "판당 클립 수", s.clipsPerMatch.toFloat(), 3f..5f, "${s.clipsPerMatch}개", steps = 1,
            ) { v -> onSettingsChange { it.copy(clipsPerMatch = v.roundToInt()) } }
        }
    }
    item {
        SectionCard("녹화 품질") {
            RecordingQuality.entries.forEach { q ->
                RadioLine(q == s.quality, "${q.label} · ${q.description}") { onSettingsChange { it.copy(quality = q) } }
            }
            Text("발열이 심하면 ‘절약’으로 낮춰 주세요. 다음 ‘매치 준비’부터 적용돼요.", color = Muted, fontSize = 12.sp)
        }
    }
    item {
        SectionCard("캡처할 소리") {
            AudioCaptureMode.entries.forEach { m ->
                RadioLine(m == s.captureMode, m.label) { onSettingsChange { it.copy(captureMode = m) } }
            }
        }
    }
    item {
        SectionCard("자동화") {
            SwitchRow("동의 후 와일드 리프트 자동 실행", s.autoLaunchGame) { v -> onSettingsChange { it.copy(autoLaunchGame = v) } }
            SwitchRow("게임 후 자동 렌더", s.autoRender) { v -> onSettingsChange { it.copy(autoRender = v) } }
            SwitchRow("렌더 후 자동 비공개 업로드", s.autoUpload) { v -> onSettingsChange { it.copy(autoUpload = v) } }
        }
    }
    item { TestRenderCard(s, onSettingsChange, actions) }
}

private fun androidx.compose.foundation.lazy.LazyListScope.creativeTab(
    state: ControlScreenState,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    actions: ControlActions,
) {
    val s = state.settings
    item { WorldPresetCard(s.world) { w -> onSettingsChange { it.copy(world = w) } } }
    item { VoiceCard(s.mix, actions) { m -> onSettingsChange { it.copy(mix = m.normalized()) } } }
    item { BgmCard(s.mix, state.assets.bgmTracks) { m -> onSettingsChange { it.copy(mix = m.normalized()) } } }
    item { AssetCard(state.assets, actions) }
}

private fun androidx.compose.foundation.lazy.LazyListScope.clipsTab(
    state: ControlScreenState,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    actions: ControlActions,
) {
    item {
        SectionCard("상태별 개수") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ClipState.entries.forEach { st ->
                    val n = state.stateCounts[st] ?: 0
                    Text(
                        "${st.label} $n",
                        color = stateColor(st),
                        fontSize = 13.sp,
                        modifier = Modifier
                            .background(stateColor(st).copy(alpha = 0.12f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = actions::runPipelineNow) { Text("지금 렌더·업로드 실행") }
                OutlinedButton(onClick = actions::retryFailed, enabled = (state.stateCounts[ClipState.FAILED] ?: 0) > 0) {
                    Text("실패 다시 시도")
                }
            }
            state.integration.pipelineMessage?.let { Text(it, color = Muted, fontSize = 12.sp) }
            val keep = state.settings.rawRetentionDays
            LabeledSlider("원본 하이라이트 보관", keep.toFloat(), 0f..30f, if (keep == 0) "업로드 즉시 삭제" else "${keep}일") { v ->
                onSettingsChange { it.copy(rawRetentionDays = v.roundToInt()) }
            }
            Text(
                "완성본은 유튜브·틱톡에 맡기고, 폰에는 원본(30초, 약 40MB)과 작은 ‘레시피’만 남겨요. 보관 기간 안에는 " +
                    "‘다시 만들기’로 압축 없는 원본에서 같은 대본 또는 새 설정으로 다시 렌더할 수 있어요.",
                color = Muted, fontSize = 12.sp,
            )
        }
    }
    if (state.clips.isEmpty()) {
        item { Text("아직 클립이 없어요. ‘매치 준비’ 후 한 판 플레이하면 여기에 쌓여요.", color = Muted) }
    }
    items(state.clips, key = { it.id }) { c -> ClipRow(c, actions) }
}

private fun androidx.compose.foundation.lazy.LazyListScope.homeTab(
    state: ControlScreenState,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    actions: ControlActions,
    goTab: (Int) -> Unit,
) {
    val h = state.home
    val s = state.settings
    val counts = state.stateCounts
    item {
        SectionCard("ALL Fiction v${h.versionName}") {
            Text(state.capture.headline, color = if (state.capture.running) Good else Muted, fontSize = 15.sp)
            Text(state.capture.detail, color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!state.capture.running) Button(onClick = actions::startCapture, modifier = Modifier.weight(1f)) { Text("매치 준비") }
                else OutlinedButton(onClick = actions::stopCapture, modifier = Modifier.weight(1f)) { Text("캡처 종료") }
                OutlinedButton(onClick = { goTab(3) }, modifier = Modifier.weight(1f)) { Text("클립 보기") }
            }
        }
    }
    item {
        SectionCard("오늘의 쇼츠") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                HomeStat("오늘 업로드", h.uploadedToday, Good)
                HomeStat("렌더 대기", (counts[ClipState.PENDING] ?: 0) + (counts[ClipState.IN_PROGRESS] ?: 0), Cyan)
                HomeStat("업로드 대기", (counts[ClipState.RENDERED] ?: 0) + (counts[ClipState.RETRY_QUEUE] ?: 0), Warn)
                HomeStat("실패", counts[ClipState.FAILED] ?: 0, Bad)
            }
            Text("하루 상한 ${s.dailyUploadCap}건 · 판당 ${if (s.testRenderMode) "1 (테스트 모드)" else s.clipsPerMatch.toString()}개", color = Muted, fontSize = 12.sp)
            (h.renderWaitReason ?: state.integration.pipelineMessage)?.let { Text(it, color = Muted, fontSize = 12.sp) }
        }
    }
    item {
        SectionCard("연결") {
            CheckRow("YouTube", state.integration.youtubeConnected)
            CheckRow("Google 드라이브 (웹앱)", h.driveConnected)
            CheckRow("Gemini (대본)", h.geminiSet)
            Text("TikTok: ${h.tiktokLabel}${if (state.integration.tiktokConnected) " · 연결됨" else ""}", fontSize = 14.sp)
            state.collect.characterName?.let { Text("웹앱 캐릭터: $it", color = Cyan, fontSize = 13.sp) }
            state.collect.voiceProfileName?.let { Text("웹앱 목소리: $it", color = Cyan, fontSize = 13.sp) }
            if (!state.integration.youtubeConnected || !h.driveConnected) {
                TextButton(onClick = { goTab(5) }) { Text("연동 탭에서 연결하기") }
            }
        }
    }
    item {
        SectionCard("폰 상태") {
            Text("배터리 ${h.batteryTempC}°C · 발열 ${h.thermalLabel}", fontSize = 14.sp,
                color = if (h.batteryTempC >= 40) Bad else if (h.batteryTempC >= 37) Warn else Good)
            Text("녹화 품질: ${s.quality.label} (${s.quality.description})", color = Muted, fontSize = 12.sp)
            Text("원본 보관 ${h.rawClipsMb}MB (${s.rawRetentionDays}일) · 남은 공간 ${"%.1f".format(h.freeSpaceGb)}GB", color = Muted, fontSize = 12.sp)
        }
    }
    item {
        SectionCard("앱 업데이트") {
            if (h.updateRepo.isBlank()) {
                Text("PC 에서 빌드한 앱이라 자동 업데이트 주소가 없어요. GitHub Releases 의 APK 로 한 번 설치하면 이후엔 여기서 업데이트돼요.", color = Muted, fontSize = 12.sp)
            } else {
                Text(
                    if (h.updateAvailable) "새 버전 v${h.updateLatest} 이 있어요 (지금 v${h.versionName})" else "지금 v${h.versionName}",
                    color = if (h.updateAvailable) Cyan else Muted, fontSize = 14.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = actions::checkUpdate, enabled = !h.updateChecking && h.updateProgress < 0) {
                        Text(if (h.updateChecking) "확인 중…" else "새 버전 확인")
                    }
                    if (h.updateAvailable) Button(onClick = actions::installUpdate, enabled = h.updateProgress < 0) { Text("받아서 설치") }
                }
                if (h.updateProgress in 0..99) LinearProgressIndicator(progress = { h.updateProgress / 100f }, modifier = Modifier.fillMaxWidth())
                Text("받는 곳: github.com/${h.updateRepo} · 설정과 로그인은 그대로 유지돼요.", color = Muted, fontSize = 12.sp)
            }
            h.updateMessage?.let { Text(it, color = Muted, fontSize = 12.sp) }
        }
    }
    item {
        SectionCard("보안") {
            SwitchRow("앱 열 때 지문·화면 잠금 확인", s.appLock) { v -> onSettingsChange { it.copy(appLock = v) } }
            Text("키와 로그인 토큰은 폰의 보안 하드웨어(Keystore)로 암호화해 저장해요. 앱을 덮어서 업데이트하면 그대로 남고, 앱을 지우면 같이 지워져요.", color = Muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun HomeStat(label: String, value: Int, color: Color) {
    Column {
        Text(value.toString(), color = color, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text(label, color = Muted, fontSize = 12.sp)
    }
}

/** 앱 잠금 화면 */
@Composable
fun LockScreen(onUnlock: () -> Unit) {
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("ALL Fiction", color = Cyan, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text("잠겨 있어요", color = Muted)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onUnlock) { Text("지문·화면 잠금으로 열기") }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.collectTab(
    state: ControlScreenState,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    actions: ControlActions,
) {
    val c = state.collect
    item {
        SectionCard("목소리 수집 모드") {
            Text(
                "시작을 누르고 화면 공유를 허용한 뒤, 다른 앱에서 드라마·인터뷰·게임 대사·음악을 틀어 주세요. " +
                    "폰은 소리만 녹음하고(조용한 구간은 건너뜀), 목소리 분리와 억양 학습은 PC 웹앱이 해요. " +
                    "노래보다 말하는 소리가 대사 억양 학습에 더 좋아요.",
                color = Muted, fontSize = 12.sp,
            )
            if (c.voiceRunning) {
                Text("● 녹음 중 ${c.voiceElapsedSec / 60}분 ${c.voiceElapsedSec % 60}초 · 저장 ${c.voiceSavedSec}초 · ${c.voiceLevelDb.roundToInt()} dB", color = Magenta, fontSize = 14.sp)
                OutlinedButton(onClick = actions::stopVoiceCollect) { Text("수집 끝내기") }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = actions::startVoiceCollect, modifier = Modifier.weight(1f)) { Text("수집 시작") }
                    OutlinedButton(onClick = actions::importVoiceFiles, modifier = Modifier.weight(1f)) { Text("파일 가져오기") }
                }
                OutlinedButton(onClick = actions::startFloCollect, modifier = Modifier.fillMaxWidth()) { Text("FLO 음악만 수집") }
                Text(
                    "FLO에서 나오는 소리만 녹음해요(게임·알림 소리 제외). PC 웹앱 ‘보이스’ 탭에서 반주를 걷어내 보컬만 남겨요. " +
                        "FLO가 녹음을 막아 두었다면 20초 뒤 경고가 떠요.",
                    color = Muted, fontSize = 11.sp,
                )
            }
            c.voiceWarning?.let { Text(it, color = Warn, fontSize = 12.sp) }
            c.voiceMessage?.let { Text(it, color = Muted, fontSize = 12.sp) }
            Text("실존 인물의 음색은 복제하지 않고, 억양·말 빠르기만 배워 새 목소리를 만들어요.", color = Muted, fontSize = 11.sp)
        }
    }
    item {
        var showCheck by rememberSaveable { mutableStateOf(false) }
        // 보이스 확인은 기본으로 무전기 효과 없이 (음색 자체를 듣기 쉽게)
        var radioOn by rememberSaveable { mutableStateOf(false) }
        SectionCard("음색 · 보이스 확인") {
            Text(
                "PC 웹앱 ‘보이스’ 탭에서 본인이나 동의를 받은 사람의 녹음으로 음색을 만들면, 영상 대사가 그 음색(살짝 변형)으로 바뀌어요. " +
                    "가수·성우 등 다른 사람의 음색은 쓰지 않아요.",
                color = Muted, fontSize = 12.sp,
            )
            Text("음색: ${c.timbreName ?: "아직 없음 (웹앱에서 만들어 보내 주세요)"}", color = if (c.timbreName != null) Cyan else Muted, fontSize = 13.sp)
            if (c.timbreDownloadPct >= 0) {
                LinearProgressIndicator(progress = { c.timbreDownloadPct / 100f }, modifier = Modifier.fillMaxWidth())
            } else if (!c.timbreModelReady) {
                OutlinedButton(onClick = actions::downloadTimbreModel, modifier = Modifier.fillMaxWidth()) {
                    Text("음색 모델 받기 (약 ${c.timbreModelMb}MB, 처음 한 번)")
                }
            } else {
                CheckRow("음색 모델 준비됨", true)
            }
            SwitchRow("영상 대사에 음색 입히기", c.timbreEnabled) { actions.setTimbreEnabled(it) }
            Button(onClick = { showCheck = true }, modifier = Modifier.fillMaxWidth()) { Text("보이스 확인 (예문 5개)") }
            c.timbreMessage?.let { Text(it, color = Muted, fontSize = 12.sp) }
        }
        if (showCheck) {
            AlertDialog(
                onDismissRequest = { actions.stopVoiceSample(); showCheck = false },
                title = { Text("보이스 확인") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val timbreOn = c.timbreEnabled && c.timbreModelReady && c.timbreName != null
                        SwitchRow("무전기 효과 (영상과 같게)", radioOn) { radioOn = it }
                        Text(
                            if (timbreOn) "지금 보이스: ${c.voiceProfileName ?: "기본 억양"} + 음색 ‘${c.timbreName}’"
                            else "지금 보이스: ${c.voiceProfileName ?: "기본 억양"} (음색 없음)",
                            color = Muted, fontSize = 12.sp,
                        )
                        com.allfiction.app.voice.VoiceSamples.lines.forEachIndexed { i, line ->
                            Column {
                                Text("${line.tag} · ${line.text}", color = if (c.samplePlaying == i) Magenta else Color.Unspecified, fontSize = 14.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = { actions.playVoiceSample(i, true, radioOn) }) { Text(if (c.samplePlaying == i) "읽는 중…" else "▶ 듣기") }
                                    if (timbreOn) TextButton(onClick = { actions.playVoiceSample(i, false, radioOn) }) { Text("음색 없이") }
                                }
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { actions.stopVoiceSample(); showCheck = false }) { Text("닫기") } },
            )
        }
    }
    item {
        SectionCard("내 챔피언 → 실사 캐릭터") {
            SwitchRow("하이라이트마다 내 챔피언 프레임 수집 (판당 3장)", state.settings.collectChampionFrames) { v ->
                onSettingsChange { it.copy(collectChampionFrames = v) }
            }
            Text("화면 가운데(내 챔피언) 부분만 잘라 웹앱으로 보내요. 실사화·수정은 PC 웹앱에서 하고, 확정하면 이 폰의 캐릭터로 자동 반영돼요.", color = Muted, fontSize = 12.sp)
            c.characterName?.let { Text("현재 웹앱 캐릭터: $it", color = Cyan, fontSize = 13.sp) }
            c.voiceProfileName?.let { Text("현재 웹앱 목소리: $it", color = Cyan, fontSize = 13.sp) }
        }
    }
    item {
        SectionCard("웹앱과 주고받기 (${c.syncName})") {
            CheckRow(if (c.syncReady) "연결됨" else "연결 안 됨 – ‘연동’ 탭에서 Google 연결", c.syncReady)
            Text("보낼 목소리 ${c.pendingVoiceFiles}개 · 챔피언 프레임 ${c.pendingFrames}장", fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = actions::syncWebApp, enabled = c.syncReady, modifier = Modifier.weight(1f)) { Text("지금 주고받기") }
                OutlinedButton(onClick = actions::exportCollected, enabled = c.pendingVoiceFiles + c.pendingFrames > 0, modifier = Modifier.weight(1f)) {
                    Text("다운로드 폴더로 내보내기")
                }
            }
            Text("연결 없이 쓰려면 ‘내보내기’ 후 Download/ALLFiction/collect 파일을 PC 웹앱에 끌어다 놓으세요.", color = Muted, fontSize = 11.sp)
            c.syncMessage?.let { Text(it, color = Muted, fontSize = 12.sp) }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.integrationTab(
    state: ControlScreenState,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    actions: ControlActions,
) {
    val s = state.settings
    val i = state.integration
    item {
        val saved = s.youtubeClientId.isNotBlank() && s.youtubeClientSecret.isNotBlank()
        // 저장돼 있으면 처음엔 접어 둠
        var open by rememberSaveable { androidx.compose.runtime.mutableStateOf(!saved) }
        CollapsibleSectionCard(
            "Google 계정 · 드라이브 (클라이언트 ID)",
            summary = if (saved) "● 저장됨" else "아직 저장 안 됨",
            summaryColor = if (saved) Good else Magenta,
            expanded = open,
            onToggle = { open = !open },
        ) {
            Text(
                "Google Cloud 콘솔에서 ‘TV 및 입력 제한 기기’ 유형 OAuth 클라이언트를 만들어 ID·보안 비밀을 넣고 ‘저장’을 눌러 주세요. " +
                    "YouTube 업로드와 웹앱 주고받기(드라이브)에 같이 쓰여요. " +
                    "드라이브는 이 앱이 만든 ‘ALL Fiction’ 폴더만 볼 수 있어요. 0.3.x 에서 연결했다면 드라이브 권한을 위해 한 번 해제 후 다시 연결해 주세요.",
                color = Muted, fontSize = 12.sp,
            )
            // 입력한 값은 ‘저장’을 눌러야 적용돼요
            var draftId by rememberSaveable(s.youtubeClientId) { androidx.compose.runtime.mutableStateOf(s.youtubeClientId) }
            var draftSecret by rememberSaveable(s.youtubeClientSecret) { androidx.compose.runtime.mutableStateOf(s.youtubeClientSecret) }
            val dirty = draftId.trim() != s.youtubeClientId || draftSecret.trim() != s.youtubeClientSecret
            val saveCtx = androidx.compose.ui.platform.LocalContext.current
            SettingField("클라이언트 ID", draftId) { draftId = it }
            SettingField("클라이언트 보안 비밀", draftSecret, secret = true) { draftSecret = it }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = {
                        val id = draftId.trim()
                        val secret = draftSecret.trim()
                        onSettingsChange { it.copy(youtubeClientId = id, youtubeClientSecret = secret) }
                        android.widget.Toast.makeText(saveCtx, "저장했어요", android.widget.Toast.LENGTH_SHORT).show()
                    },
                    enabled = dirty,
                ) { Text("저장") }
                Text(
                    when {
                        dirty -> "저장하지 않은 변경이 있어요"
                        s.youtubeClientId.isNotBlank() && s.youtubeClientSecret.isNotBlank() -> "● 저장됨"
                        else -> "ID와 보안 비밀을 넣고 저장해 주세요"
                    },
                    color = if (dirty) Magenta else Muted, fontSize = 12.sp,
                )
            }
        }
    }
    item {
        SectionCard("YouTube (비공개 업로드)") {
            val saved = s.youtubeClientId.isNotBlank() && s.youtubeClientSecret.isNotBlank()
            Text("업로드는 항상 비공개 + ‘AI 생성·변형 콘텐츠’ 표시로 올라가요.", color = Muted, fontSize = 12.sp)
            if (!saved) Text("먼저 위 ‘Google 계정 · 드라이브’에 클라이언트 ID·보안 비밀을 저장해 주세요.", color = Magenta, fontSize = 12.sp)
            if (i.userCode != null) {
                val ctx = androidx.compose.ui.platform.LocalContext.current
                val url = i.verificationUrl ?: "https://www.google.com/device"
                val code = i.userCode
                fun copyCode() {
                    ctx.getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText("YouTube 연결 코드", code))
                }
                Text("아래 주소를 눌러 브라우저를 열고, 코드를 붙여 넣으세요. (주소를 누르면 코드도 같이 복사돼요)", fontSize = 13.sp)
                Text(
                    url, color = Cyan, fontSize = 16.sp,
                    textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
                    modifier = Modifier.clickable {
                        copyCode()
                        android.widget.Toast.makeText(ctx, "코드를 복사했어요. 브라우저에서 붙여 넣으세요.", android.widget.Toast.LENGTH_SHORT).show()
                        runCatching {
                            ctx.startActivity(
                                android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }.onFailure {
                            android.widget.Toast.makeText(ctx, "브라우저를 열 수 없어요. 주소를 직접 열어 주세요.", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }.padding(vertical = 4.dp),
                )
                Text(
                    code, color = Magenta, fontSize = 28.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.clickable {
                        copyCode()
                        android.widget.Toast.makeText(ctx, "코드를 복사했어요", android.widget.Toast.LENGTH_SHORT).show()
                    }.padding(vertical = 4.dp),
                )
                Text("코드를 누르면 복사돼요", color = Muted, fontSize = 12.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!i.youtubeConnected) {
                    Button(onClick = actions::connectYouTube, enabled = saved) {
                        Text("YouTube 연결")
                    }
                } else {
                    Text("● 연결됨", color = Good, modifier = Modifier.padding(top = 10.dp))
                    OutlinedButton(onClick = actions::disconnectYouTube) { Text("연결 해제") }
                }
            }
            i.youtubeMessage?.let { Text(it, color = Muted, fontSize = 12.sp) }
            LabeledSlider("하루 업로드 상한", s.dailyUploadCap.toFloat(), 1f..6f, "${s.dailyUploadCap}건", steps = 4) { v ->
                onSettingsChange { it.copy(dailyUploadCap = v.roundToInt()) }
            }
            SwitchRow("업로드한 완성본을 갤러리에 보관 (틱톡 등 재업로드용)", s.keepFinalInGallery) { v ->
                onSettingsChange { it.copy(keepFinalInGallery = v) }
            }
            Text("비슷한 영상이 한꺼번에 많이 올라가지 않도록 하루 상한을 두고, 넘친 것은 다음 날로 넘겨요.", color = Muted, fontSize = 12.sp)
        }
    }
    item {
        SectionCard("TikTok") {
            ChipRow(TikTokMode.entries, s.tiktokMode, { it.label }) { v -> onSettingsChange { it.copy(tiktokMode = v) } }
            Text(s.tiktokMode.description, color = Muted, fontSize = 12.sp)
            if (s.tiktokMode == TikTokMode.INBOX) {
                Text(
                    "developers.tiktok.com 에서 앱을 만들고 Login Kit + Content Posting API(video.upload)를 추가하세요. " +
                        "리다이렉트 URI 에는 웹앱 주소의 tiktok-callback.html 을 넣어요. 초안은 TikTok 앱에서 ‘AI 생성 콘텐츠’ 표시를 켜고 게시해 주세요.",
                    color = Muted, fontSize = 12.sp,
                )
                SettingField("Client key", s.tiktokClientKey) { v -> onSettingsChange { it.copy(tiktokClientKey = v.trim()) } }
                SettingField("Client secret", s.tiktokClientSecret, secret = true) { v -> onSettingsChange { it.copy(tiktokClientSecret = v.trim()) } }
                SettingField("리다이렉트 URI (https://…/tiktok-callback.html)", s.tiktokRedirectUri, keyboard = KeyboardType.Uri) { v -> onSettingsChange { it.copy(tiktokRedirectUri = v.trim()) } }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!i.tiktokConnected) {
                        Button(onClick = actions::connectTikTok, enabled = s.tiktokClientKey.isNotBlank() && s.tiktokClientSecret.isNotBlank() && s.tiktokRedirectUri.startsWith("https://")) {
                            Text("TikTok 연결")
                        }
                    } else {
                        Text("● 연결됨", color = Good, modifier = Modifier.padding(top = 10.dp))
                        OutlinedButton(onClick = actions::disconnectTikTok) { Text("연결 해제") }
                    }
                }
            }
            i.tiktokMessage?.let { Text(it, color = Muted, fontSize = 12.sp) }
        }
    }
    item {
        SectionCard("대본 생성 (Gemini 무료 티어, 선택)") {
            Text("비워 두면 오프라인 템플릿으로 대본을 만들어요.", color = Muted, fontSize = 12.sp)
            SettingField("Gemini API 키", s.geminiApiKey, secret = true) { v -> onSettingsChange { it.copy(geminiApiKey = v.trim()) } }
            SettingField("모델 이름", s.geminiModel) { v -> onSettingsChange { it.copy(geminiModel = v.trim()) } }
        }
    }
    item {
        SectionCard("트렌드 동기화 (Cloudflare R2 · Supabase, 선택)") {
            SettingField("trends.json 주소 (R2 공개 URL)", s.trendsJsonUrl, keyboard = KeyboardType.Uri) { v -> onSettingsChange { it.copy(trendsJsonUrl = v.trim()) } }
            SettingField("Supabase URL", s.supabaseUrl, keyboard = KeyboardType.Uri) { v -> onSettingsChange { it.copy(supabaseUrl = v.trim()) } }
            SettingField("Supabase anon 키", s.supabaseAnonKey, secret = true) { v -> onSettingsChange { it.copy(supabaseAnonKey = v.trim()) } }
            OutlinedButton(onClick = actions::syncTrends) { Text("지금 동기화") }
            i.trendMessage?.let { Text(it, color = Muted, fontSize = 12.sp) }
        }
    }
}

// ───────────────────────── 카드들 ─────────────────────────

@Composable
private fun CaptureCard(c: CaptureStatusView, actions: ControlActions) {
    val color = when {
        c.error != null -> Bad
        c.running && c.gameForeground -> Good
        c.running -> Warn
        else -> Muted
    }
    Column(
        Modifier
            .fillMaxWidth()
            .background(color.copy(alpha = 0.14f), RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(c.headline, color = color, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Text(c.detail, fontSize = 13.sp)
        if (c.running) {
            Text(
                "레벨 ${fmtDb(c.levelDb)} dB · 배경 ${fmtDb(c.baselineDb)} dB · 이번 판 하이라이트 ${c.markersThisMatch}개 · ${c.elapsedSec / 60}분 ${c.elapsedSec % 60}초",
                color = Muted, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
            )
        }
        c.error?.let { Text(it, color = Bad, fontSize = 13.sp) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!c.running) {
                Button(onClick = actions::startCapture, modifier = Modifier.weight(1f)) { Text("매치 준비 (캡처 시작)") }
            } else {
                Button(
                    onClick = actions::stopCapture,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = Bad),
                ) { Text("캡처 종료") }
            }
            OutlinedButton(onClick = actions::launchWildRift, modifier = Modifier.weight(1f)) { Text("와일드 리프트 실행") }
        }
    }
}

@Composable
private fun TestRenderCard(
    s: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    actions: ControlActions,
) {
    SectionCard("단독 1클립 테스트 렌더") {
        SwitchRow("테스트 모드 (판당 1클립만 렌더, 업로드 안 함)", s.testRenderMode) { v ->
            onSettingsChange { it.copy(testRenderMode = v) }
        }
        Text("결과는 갤러리(동영상 > ALLFiction)에 저장돼요. 파이프라인 점검용이에요.", color = Muted, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = actions::testRenderLatest, modifier = Modifier.weight(1f)) { Text("최근 클립으로") }
            OutlinedButton(onClick = actions::testRenderFromGallery, modifier = Modifier.weight(1f)) { Text("갤러리 영상으로") }
        }
    }
}

@Composable
private fun WorldPresetCard(world: CharacterWorldConfig, onChange: (CharacterWorldConfig) -> Unit) {
    SectionCard("세계관 프리셋") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CharacterWorldConfig.presets.forEach { p ->
                FilterChip(
                    selected = world.presetId == p.presetId,
                    onClick = { onChange(p) },
                    label = { Text(p.characterCodename) },
                )
            }
        }
        SettingField("코드네임", world.characterCodename) { v -> onChange(world.copy(characterCodename = v)) }
        SettingField("조직", world.organization) { v -> onChange(world.copy(organization = v)) }
        SettingField("도시·배경 키워드 (쉼표로 구분)", world.cityKeywords.joinToString(", ")) { v ->
            onChange(world.copy(cityKeywords = v.split(',').map { it.trim() }.filter { it.isNotEmpty() }))
        }
        SettingField("성격", world.personality) { v -> onChange(world.copy(personality = v)) }
        SettingField("시놉시스 1줄 (업로드 설명에 들어감)", world.synopsis) { v -> onChange(world.copy(synopsis = v)) }
        SettingField("고정 해시태그 (공백으로 구분)", world.hashtags.joinToString(" ")) { v ->
            onChange(world.copy(hashtags = v.split(' ').map { it.trim() }.filter { it.isNotEmpty() }))
        }
    }
}

@Composable
private fun VoiceCard(mix: AudioMixConfig, actions: ControlActions, onChange: (AudioMixConfig) -> Unit) {
    SectionCard("보이스") {
        VoiceProfiles.all.forEach { p ->
            RadioLine(mix.voiceProfileId == p.id, "${p.label} · ${p.description}") { onChange(mix.copy(voiceProfileId = p.id)) }
        }
        LabeledSlider("말하기 속도", mix.voiceSpeed, AudioMixConfig.SPEED_MIN..AudioMixConfig.SPEED_MAX, String.format(Locale.US, "%.2fx", mix.voiceSpeed)) {
            onChange(mix.copy(voiceSpeed = it))
        }
        LabeledSlider("피치", mix.voicePitch, AudioMixConfig.PITCH_MIN..AudioMixConfig.PITCH_MAX, pct(mix.voicePitch - 1f, signed = true)) {
            onChange(mix.copy(voicePitch = it))
        }
        LabeledSlider("무전기 필터 강도", mix.radioFilterMix, 0f..1f, if (mix.radioFilterMix < 0.005f) "끔 (원음)" else pct(mix.radioFilterMix)) {
            onChange(mix.copy(radioFilterMix = it))
        }
        OutlinedButton(onClick = actions::previewVoice) { Text("미리 듣기") }
    }
}

@Composable
private fun BgmCard(mix: AudioMixConfig, tracks: List<String>, onChange: (AudioMixConfig) -> Unit) {
    SectionCard("BGM · 믹스") {
        if (tracks.isEmpty()) {
            Text("assets/bgm 폴더에 BGM 이 없어요. 없으면 BGM 없이 렌더합니다.", color = Warn, fontSize = 13.sp)
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                tracks.forEach { t ->
                    FilterChip(selected = mix.bgmTrackId == t, onClick = { onChange(mix.copy(bgmTrackId = t)) }, label = { Text(t) })
                }
            }
        }
        LabeledSlider("BGM 볼륨", mix.bgmBaseVolume, 0f..1f, pct(mix.bgmBaseVolume)) { onChange(mix.copy(bgmBaseVolume = it)) }
        LabeledSlider("대사 구간 덕킹", mix.duckingAttenuation, AudioMixConfig.DUCK_MIN..AudioMixConfig.DUCK_MAX, "${pct(mix.duckingAttenuation)} 감쇠") {
            onChange(mix.copy(duckingAttenuation = it))
        }
        LabeledSlider("게임 원본 소리", mix.gameAudioVolume, 0f..1f, pct(mix.gameAudioVolume)) { onChange(mix.copy(gameAudioVolume = it)) }
        Text("우선순위: 보이스 → 효과음 → BGM. 최종 음량은 ${mix.targetLufs.roundToInt()} LUFS 로 맞춰요.", color = Muted, fontSize = 12.sp)
    }
}

@Composable
private fun AssetCard(a: AssetLibrary.Summary, actions: ControlActions) {
    SectionCard("에셋 (최초 1회 준비)") {
        Text(
            "휴대폰 폴더 하나에 characters · bgm · sfx · voice_samples 하위 폴더를 만들어 파일을 넣고, 아래 버튼으로 그 폴더를 고르세요.",
            color = Muted, fontSize = 12.sp,
        )
        CheckRow("캐릭터 4각도 (${4 - a.missingAngles.size}/4)", a.missingAngles.isEmpty(), a.missingAngles.joinToString { it.fileStem })
        CheckRow("배경 3종 (${3 - a.missingBackgrounds.size}/3)", a.missingBackgrounds.isEmpty(), a.missingBackgrounds.joinToString { it.fileStem })
        CheckRow("BGM ${a.bgmTracks.size}곡", a.bgmTracks.isNotEmpty())
        CheckRow("효과음 ${5 - a.missingSfx.size}/5", a.missingSfx.isEmpty(), a.missingSfx.joinToString())
        CheckRow("보이스 참조 샘플 ${a.voiceSamples.size}개 (선택)", a.voiceSamples.isNotEmpty())
        Text("빠진 이미지·효과음은 앱이 기본 카드·합성음으로 대신 채워요.", color = Muted, fontSize = 12.sp)
        OutlinedButton(onClick = actions::importAssets) { Text("에셋 폴더 선택해서 가져오기") }
    }
}

private val timeFmt = SimpleDateFormat("MM/dd HH:mm", Locale.KOREA)

@Composable
private fun ClipRow(c: ClipEntity, actions: ControlActions) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Panel, RoundedCornerShape(10.dp))
            .padding(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(c.title ?: c.fileName, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(c.state.label, color = stateColor(c.state), fontSize = 13.sp)
        }
        Text(
            "${timeFmt.format(Date(c.timestampMs))} · 강도 ${(c.intensityScore * 100).roundToInt()} · 병합 ${c.mergedPeakCount}회" +
                (if (c.isTestRender) " · 테스트" else "") +
                (c.youtubeVideoId?.let { " · youtu.be/$it" } ?: ""),
            color = Muted, fontSize = 12.sp,
        )
        c.lastError?.let { Text(it, color = Bad, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        if (c.rawPath != null && c.state in setOf(ClipState.UPLOADED, ClipState.TEST_DONE, ClipState.RENDERED)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { actions.rerender(c, sameRecipe = true) }) { Text("같은 대본으로 다시 만들기") }
                TextButton(onClick = { actions.rerender(c, sameRecipe = false) }) { Text("지금 설정으로 새로") }
            }
        }
        if (c.renderedPath != null && c.state in setOf(ClipState.UPLOADED, ClipState.TEST_DONE, ClipState.RENDERED)) {
            TextButton(onClick = { actions.shareToTikTok(c) }) { Text("틱톡으로 공유") }
        }
    }
}

private fun stateColor(s: ClipState): Color = when (s) {
    ClipState.UPLOADED -> Good
    ClipState.FAILED -> Bad
    ClipState.RETRY_QUEUE, ClipState.IN_PROGRESS -> Warn
    ClipState.RENDERED, ClipState.PENDING -> Cyan
    ClipState.CAPTURED -> Magenta
    ClipState.DISCARDED -> Muted
    ClipState.TEST_DONE -> Good
}

// ───────────────────────── 작은 부품 ─────────────────────────

@Composable
private fun Header(subtitle: String) {
    Column(Modifier.padding(top = 16.dp)) {
        Text("ALL Fiction", color = Cyan, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Text(subtitle, color = Muted)
    }
}

@Composable
fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

/** 제목을 누르면 접고 펼치는 카드 */
@Composable
fun CollapsibleSectionCard(
    title: String,
    summary: String?,
    summaryColor: Color,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(title, fontWeight = FontWeight.Bold)
                    if (summary != null) Text(summary, color = summaryColor, fontSize = 12.sp)
                }
                Text(if (expanded) "접기 ▲" else "펼치기 ▼", color = Cyan, fontSize = 13.sp)
            }
            if (expanded) content()
        }
    }
}

@Composable
private fun PermissionRow(label: String, ok: Boolean, help: String?, actionLabel: String?, onAction: () -> Unit) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (ok) "●" else "○", color = if (ok) Good else Bad)
            Spacer(Modifier.width(8.dp))
            Text(label, modifier = Modifier.weight(1f))
            if (ok || actionLabel == null) {
                Text(if (ok) "완료" else "판마다", color = if (ok) Good else Warn, fontSize = 13.sp)
            } else {
                TextButton(onClick = onAction) { Text(actionLabel) }
            }
        }
        help?.let { Text(it, color = Muted, fontSize = 12.sp, modifier = Modifier.padding(start = 20.dp)) }
    }
}

@Composable
private fun CheckRow(label: String, ok: Boolean, missing: String = "") {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (ok) "●" else "○", color = if (ok) Good else Warn)
        Spacer(Modifier.width(8.dp))
        Text(label, fontSize = 14.sp)
        if (!ok && missing.isNotBlank()) {
            Spacer(Modifier.width(6.dp))
            Text("빠짐: $missing", color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun <T> ChipRow(values: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        values.forEach { v ->
            FilterChip(selected = v == selected, onClick = { onSelect(v) }, label = { Text(label(v)) })
        }
    }
}

@Composable
private fun RadioLine(selected: Boolean, label: String, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick)
        Text(label, fontSize = 14.sp)
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f), fontSize = 14.sp)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    valueText: String,
    steps: Int = 0,
    onChange: (Float) -> Unit,
) {
    Column {
        Row {
            Text(label, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text(valueText, color = Cyan, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
        }
        Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = onChange, valueRange = range, steps = steps)
    }
}

@Composable
private fun SettingField(
    label: String,
    value: String,
    secret: Boolean = false,
    keyboard: KeyboardType = KeyboardType.Text,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else keyboard),
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun pct(v: Float, signed: Boolean = false): String {
    val n = (v * 100).roundToInt()
    return if (signed && n > 0) "+$n%" else "$n%"
}

private fun fmtDb(db: Float): String = if (db <= -119f) "-∞" else String.format(Locale.US, "%.1f", db)
