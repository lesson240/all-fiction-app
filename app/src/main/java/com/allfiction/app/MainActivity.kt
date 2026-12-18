package com.allfiction.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.MediaPlayer
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import com.allfiction.app.assets.AssetLibrary
import com.allfiction.app.capture.CaptureBus
import com.allfiction.app.capture.RingBufferCaptureService
import com.allfiction.app.core.AppPaths
import com.allfiction.app.creative.EmotionTone
import com.allfiction.app.data.ClipEntity
import com.allfiction.app.trend.TrendSyncManager
import com.allfiction.app.upload.YouTubeAuth
import com.allfiction.app.voice.FilteredFreeTtsEngine
import com.allfiction.app.work.ClipPipeline
import com.allfiction.app.work.PipelineScheduler
import com.allfiction.app.work.PipelineStatus
import com.allfiction.app.core.PermissionStatus
import com.allfiction.app.core.SettingsStore
import com.allfiction.app.core.WILD_RIFT_PACKAGE
import com.allfiction.app.data.AppDatabase
import com.allfiction.app.data.ClipState
import com.allfiction.app.ui.AllFictionTheme
import com.allfiction.app.ui.CaptureStatusView
import com.allfiction.app.ui.ControlActions
import com.allfiction.app.ui.ControlScreenState
import com.allfiction.app.ui.IntegrationStatusView
import com.allfiction.app.ui.OnboardingAndControlScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.allfiction.app.data.fileName
import com.allfiction.app.cloud.CloudSync
import com.allfiction.app.collect.VoiceCollectBus
import com.allfiction.app.collect.VoiceCollectService
import com.allfiction.app.ui.CollectStatusView

class MainActivity : ComponentActivity(), ControlActions {

    private val settings by lazy { SettingsStore.get(this) }
    private val db by lazy { AppDatabase.get(this) }
    private val assets by lazy { AssetLibrary(this) }

    private val permissions = mutableStateOf<PermissionStatus?>(null)
    private val assetSummary = mutableStateOf<AssetLibrary.Summary?>(null)
    private val integration = mutableStateOf(IntegrationStatusView())
    private val home = mutableStateOf(com.allfiction.app.ui.HomeStatusView())
    /** 앱 잠금: 켜져 있으면 처음 열 때와 3분 넘게 밖에 있다 돌아올 때 확인 */
    private val locked = mutableStateOf(false)
    private var lastStopMs = 0L
    private var unlockedOnce = false
    private val youtubeAuth by lazy { YouTubeAuth(this) }
    private val pipeline by lazy { ClipPipeline(this) }
    private val cloudSync by lazy { CloudSync(this) }
    private val tiktokAuth by lazy { com.allfiction.app.upload.TikTokAuth(this) }
    private val updater by lazy { com.allfiction.app.update.AppUpdater(this) }
    private var previewPlayer: MediaPlayer? = null

    private val runtimePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                startForegroundService(RingBufferCaptureService.startIntent(this, result.resultCode, data))
                if (settings.current.autoLaunchGame) {
                    // 서비스가 먼저 포그라운드로 올라가도록 잠깐 기다린 뒤 게임 실행
                    window.decorView.postDelayed({ launchWildRift() }, 800)
                }
            } else {
                toast("화면 공유를 허용해야 하이라이트를 녹화할 수 있어요.")
            }
        }

    private val captureAfterPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            refresh()
            if (granted[Manifest.permission.RECORD_AUDIO] == true) launchProjectionConsent()
            else toast("오디오 녹음 권한이 있어야 게임 소리로 하이라이트를 찾을 수 있어요.")
        }

    private val settingsReturnLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh() }

    private val galleryVideoLauncher =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
            if (uri != null) testRenderFromUri(uri)
        }

    private val voiceProjectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                val src = pendingVoiceSource
                startForegroundService(VoiceCollectService.startIntent(this, result.resultCode, data, src))
                toast(if (src == VoiceCollectService.FLO_PACKAGE) "이제 FLO에서 음악을 틀어 주세요." else "이제 다른 앱에서 음악·영상을 틀어 주세요.")
            } else {
                toast("화면 공유를 허용해야 다른 앱 소리를 녹음할 수 있어요.")
            }
        }

    private val voiceAfterPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            refresh()
            if (granted[Manifest.permission.RECORD_AUDIO] == true) launchVoiceConsent()
            else toast("오디오 녹음 권한이 필요해요.")
        }

    private val audioImportLauncher =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris: List<Uri> ->
            if (uris.isNotEmpty()) importVoiceFrom(uris)
        }

    private val assetTreeLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            if (uri != null) importAssetsFrom(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 지난번에 앱이 죽었으면 먼저 오류 화면을 보여 줌 (복사해서 알려 주기)
        if (savedInstanceState == null && com.allfiction.app.crash.CrashReporter.pending(this) != null) {
            startActivity(Intent(this, com.allfiction.app.crash.CrashActivity::class.java))
            finish()
            return
        }
        enableEdgeToEdge()
        refresh()
        com.allfiction.app.voice.Timbre.refresh(this)
        handleUpdateResult(intent)
        handleDeepLink(intent)
        setContent {
            AllFictionTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                  if (locked.value) {
                    com.allfiction.app.ui.LockScreen(onUnlock = ::promptUnlock)
                  } else {
                    val s by settings.state.collectAsState()
                    val clipsFlow = remember { db.clipDao().observeRecent(100) }
                    val countsFlow = remember { db.clipDao().observeStateCounts() }
                    val clips by clipsFlow.collectAsState(initial = emptyList())
                    val counts by countsFlow.collectAsState(initial = emptyList())
                    val capture = captureStatus()
                    val pipelineMsg by PipelineStatus.message.collectAsState()
                    val voice by VoiceCollectBus.state.collectAsState()
                    val cloud by CloudSync.status.collectAsState()
                    val upd by com.allfiction.app.update.AppUpdater.state.collectAsState()
                    val timbre by com.allfiction.app.voice.Timbre.state.collectAsState()
                    OnboardingAndControlScreen(
                        state = ControlScreenState(
                            settings = s,
                            permissions = permissions.value ?: PermissionStatus.check(this),
                            assets = assetSummary.value ?: assets.summary(),
                            capture = capture,
                            integration = integration.value.copy(
                                youtubeConnected = youtubeAuth.isConnected,
                                tiktokConnected = tiktokAuth.isConnected,
                                pipelineMessage = pipelineMsg,
                            ),
                            clips = clips,
                            stateCounts = counts.associate { it.state to it.count },
                            home = home.value.copy(
                                geminiSet = s.geminiApiKey.isNotBlank(),
                                tiktokLabel = s.tiktokMode.label,
                                driveConnected = youtubeAuth.hasDrive,
                                updateRepo = upd.repo,
                                updateChecking = upd.checking,
                                updateAvailable = upd.available,
                                updateLatest = upd.latest?.version,
                                updateProgress = upd.downloadedPct,
                                updateMessage = upd.message,
                            ),
                            collect = CollectStatusView(
                                voiceRunning = voice.running,
                                voiceElapsedSec = voice.elapsedSec,
                                voiceSavedSec = voice.savedSec,
                                voiceLevelDb = voice.levelDb,
                                voiceWarning = voice.warning,
                                voiceMessage = voice.lastMessage,
                                pendingVoiceFiles = cloud.pendingVoiceFiles,
                                pendingFrames = cloud.pendingFrames,
                                syncReady = youtubeAuth.hasDrive,
                                voiceProfileName = cloud.voiceProfileName,
                                characterName = cloud.characterName,
                                syncMessage = cloud.lastMessage,
                                timbreName = timbre.profileName,
                                timbreModelReady = timbre.modelReady,
                                timbreModelMb = com.allfiction.app.voice.Timbre.MODEL_MB,
                                timbreDownloadPct = timbre.downloadPct,
                                timbreEnabled = timbre.enabled,
                                timbreMessage = timbre.message,
                                samplePlaying = samplePlaying.intValue,
                            ),
                        ),
                        onSettingsChange = settings::update,
                        actions = this,
                    )
                  }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUpdateResult(intent)
        handleDeepLink(intent)
    }

    /** 앱 안 업데이트: 설치 세션 결과 (확인 창 띄우기 / 완료·실패 표시) */
    private fun handleUpdateResult(intent: Intent?) {
        if (intent?.action != com.allfiction.app.update.AppUpdater.ACTION_INSTALL_RESULT) return
        intent.action = null
        updater.handleResultIntent(this, intent)
    }

        /** TikTok 로그인 후 웹앱 콜백 페이지가 allfiction://tiktok?code=… 로 앱을 다시 엽니다 */
    private fun handleDeepLink(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "allfiction" || uri.host != "tiktok") return
        intent.data = null
        lifecycleScope.launch {
            val msg = runCatching { tiktokAuth.handleCallback(uri); "TikTok 연결 완료! 업로드 때 TikTok 받은편지함으로 초안이 가요." }
                .getOrElse { "TikTok 연결 실패: ${it.message}" }
            integration.value = integration.value.copy(tiktokMessage = msg)
            toast(msg)
        }
    }

    override fun onDestroy() {
        previewPlayer?.release()
        previewPlayer = null
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        val s = settings.current
        if (s.appLock && (!unlockedOnce || System.currentTimeMillis() - lastStopMs > 3 * 60_000L)) {
            locked.value = true
            promptUnlock()
        }
    }

    override fun onStop() {
        super.onStop()
        lastStopMs = System.currentTimeMillis()
    }

    private fun promptUnlock() {
        val prompt = android.hardware.biometrics.BiometricPrompt.Builder(this)
            .setTitle("ALL Fiction 열기")
            .setSubtitle("지문 또는 화면 잠금으로 확인해요")
            .setAllowedAuthenticators(
                android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
            .build()
        try {
        prompt.authenticate(android.os.CancellationSignal(), mainExecutor, object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult?) {
                locked.value = false
                unlockedOnce = true
            }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                // 화면 잠금이 설정 안 된 폰이면 잠금을 쓸 수 없으니 풀어 둡니다
                if (errorCode == android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL ||
                    errorCode == android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT) {
                    locked.value = false
                    unlockedOnce = true
                    toast("이 폰에 화면 잠금이 없어 앱 잠금을 쓸 수 없어요.")
                }
            }
        })
        } catch (e: Exception) {
            // 잠금 확인 창을 못 띄우면 앱이 꺼지지 않도록 잠금을 풀고 기록만 남김
            com.allfiction.app.crash.CrashReporter.record(this, e, "앱 잠금 확인", fatal = false)
            locked.value = false
            unlockedOnce = true
            toast("앱 잠금 확인 창을 열 수 없어 잠금 없이 열었어요.")
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        permissions.value = PermissionStatus.check(this)
        assetSummary.value = assets.summary()
        cloudSync.refreshStatus()
        refreshHome()
    }

    /** 홈 탭 숫자 (가벼운 계산만) */
    private fun refreshHome() {
        lifecycleScope.launch {
            val h = withContext(Dispatchers.IO) {
                val guard = com.allfiction.app.render.RenderGuard(this@MainActivity)
                val st = guard.status()
                val paths = AppPaths(this@MainActivity)
                val rawMb = (paths.rawClips.listFiles()?.sumOf { it.length() } ?: 0L) / 1_000_000
                val free = filesDir.usableSpace / 1e9f
                val thermal = when (st.thermal) {
                    android.os.PowerManager.THERMAL_STATUS_NONE -> "정상"
                    android.os.PowerManager.THERMAL_STATUS_LIGHT -> "약간 따뜻"
                    android.os.PowerManager.THERMAL_STATUS_MODERATE -> "따뜻함"
                    android.os.PowerManager.THERMAL_STATUS_SEVERE -> "뜨거움"
                    else -> "매우 뜨거움"
                }
                com.allfiction.app.ui.HomeStatusView(
                    versionName = BuildConfigCompat.versionName(this@MainActivity),
                    uploadedToday = db.clipDao().uploadedSince(com.allfiction.app.work.todayStartMs()),
                    batteryTempC = st.batteryTempC,
                    thermalLabel = thermal,
                    renderWaitReason = guard.blockReason()?.let { "렌더 대기 이유: $it" },
                    rawClipsMb = rawMb.toInt(),
                    freeSpaceGb = free,
                )
            }
            home.value = h
            updater.autoCheck()
        }
    }

    override fun checkUpdate() {
        lifecycleScope.launch { updater.check() }
    }

    override fun installUpdate() {
        lifecycleScope.launch { updater.downloadAndInstall() }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ───────── 캡처 상태 ─────────

    @androidx.compose.runtime.Composable
    private fun captureStatus(): CaptureStatusView {
        val c by CaptureBus.state.collectAsState()
        val headline = when {
            c.error != null && !c.running -> "캡처가 멈췄어요"
            !c.running -> "대기 중"
            c.thermalThrottled -> "발열 보호: 영상 녹화 일시정지"
            c.gameForeground -> "녹화 중 · 하이라이트 자동 감지"
            else -> "와일드 리프트를 기다리는 중"
        }
        val detail = when {
            !c.running -> c.lastMessage ?: CaptureStatusView().detail
            !c.usageAccess -> "사용 정보 접근이 꺼져 있어 화면과 상관없이 계속 녹화해요. ${c.videoSize ?: ""}"
            else -> listOfNotNull(c.lastMessage, c.videoSize, "버퍼 ${c.ringSeconds}초 · ${c.ringMegabytes}MB").joinToString(" · ")
        }
        return CaptureStatusView(
            running = c.running,
            gameForeground = c.gameForeground,
            headline = headline,
            detail = detail,
            levelDb = c.rmsDb,
            baselineDb = c.baselineDb,
            markersThisMatch = c.markersThisMatch,
            elapsedSec = c.matchElapsedSec,
            error = c.error,
        )
    }

    // ───────── 권한 ─────────

    override fun requestRuntimePermissions() {
        runtimePermissionLauncher.launch(
            arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        )
    }

    override fun requestBatteryExemption() {
        try {
            settingsReturnLauncher.launch(PermissionStatus.batteryExemptionIntent(this))
        } catch (_: ActivityNotFoundException) {
            toast("배터리 설정 화면을 열 수 없어요. 설정 > 애플리케이션 > ALL Fiction > 배터리에서 ‘제한 없음’으로 바꿔 주세요.")
        }
    }

    override fun openUsageAccess() {
        try {
            settingsReturnLauncher.launch(PermissionStatus.usageAccessIntent(this))
        } catch (_: ActivityNotFoundException) {
            settingsReturnLauncher.launch(PermissionStatus.usageAccessFallbackIntent())
        }
    }

    // ───────── 에셋 ─────────

    override fun importAssets() {
        assetTreeLauncher.launch(null)
    }

    private fun importAssetsFrom(uri: Uri) {
        lifecycleScope.launch {
            val n = runCatching { assets.importFromTree(uri) }
            refresh()
            toast(n.fold({ "에셋 ${it}개를 가져왔어요." }, { "가져오기 실패: ${it.message}" }))
        }
    }

    // ───────── 캡처 (2단계) ─────────

    override fun startCapture() {
        CaptureBus.update { it.copy(error = null) }
        val p = PermissionStatus.check(this)
        if (!p.recordAudio || !p.notifications) {
            captureAfterPermissionLauncher.launch(
                arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            )
        } else {
            launchProjectionConsent()
        }
    }

    /** Android 14+ : 캡처 세션마다 1번 동의. 소리까지 잡으려면 ‘전체 화면’ 공유로 고정합니다. */
    private fun launchProjectionConsent() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()))
    }

    override fun stopCapture() {
        startService(RingBufferCaptureService.actionIntent(this, RingBufferCaptureService.ACTION_STOP))
    }

    override fun launchWildRift() {
        val intent = packageManager.getLaunchIntentForPackage(WILD_RIFT_PACKAGE)
        if (intent == null) toast("와일드 리프트가 설치되어 있지 않아요.")
        else startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ───────── 렌더 · 업로드 · 동기화 ─────────

    /** 가장 최근 원본 클립을 복사해서 ‘테스트(업로드 안 함)’로 렌더 */
    override fun testRenderLatest() {
        lifecycleScope.launch {
            val dao = db.clipDao()
            val src = withContext(Dispatchers.IO) {
                dao.observeRecent(50).first().firstOrNull { c -> c.rawPath?.let { File(it).exists() } == true }
            }
            if (src == null) {
                toast("원본 클립이 아직 없어요. ‘갤러리 영상으로’를 써 보세요.")
                return@launch
            }
            queueTestClip { dst -> File(src.rawPath!!).copyTo(dst, overwrite = true) }
        }
    }

    override fun testRenderFromGallery() {
        galleryVideoLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }

    private fun testRenderFromUri(uri: Uri) {
        lifecycleScope.launch {
            queueTestClip { dst ->
                contentResolver.openInputStream(uri)?.use { input -> dst.outputStream().use { input.copyTo(it) } }
                    ?: error("영상을 열 수 없어요")
            }
        }
    }

    private suspend fun queueTestClip(copy: (File) -> Unit) {
        val now = System.currentTimeMillis()
        val clip = ClipEntity(
            matchId = "test",
            timestampMs = now,
            clipIdx = 0,
            intensityScore = 0.85f,
            mergedPeakCount = 2,
            state = ClipState.PENDING,
            isTestRender = true,
            worldPresetId = settings.current.world.presetId,
        )
        val dst = File(AppPaths(this).rawClips, clip.fileName)
        val ok = withContext(Dispatchers.IO) {
            runCatching { copy(dst); db.clipDao().insert(clip.copy(rawPath = dst.absolutePath)) }.isSuccess
        }
        if (!ok) { toast("테스트 클립을 준비하지 못했어요."); return }
        PipelineScheduler.enqueueRender(this)
        toast("테스트 렌더를 시작했어요. 결과는 갤러리 > ALLFiction 에 저장돼요.")
    }

    override fun previewVoice() {
        lifecycleScope.launch {
            toast("보이스를 만드는 중…")
            val s = settings.current
            val engine = pipeline.voiceEngine(s.mix.voiceProfileId)
            val r = runCatching {
                engine.synthesize("여기는 ${s.world.characterCodename}. 작전 지역에 진입한다.", EmotionTone.COLD, s.mix)
            }
            (engine as? FilteredFreeTtsEngine)?.shutdown()
            r.onSuccess { f ->
                previewPlayer?.release()
                previewPlayer = MediaPlayer().apply {
                    setDataSource(f.absolutePath)
                    setOnCompletionListener { it.release(); f.delete(); previewPlayer = null }
                    prepare()
                    start()
                }
            }.onFailure { toast("보이스 합성 실패: ${it.message}") }
        }
    }

    // ───────── 음색 · 보이스 확인 ─────────

    private val samplePlaying = androidx.compose.runtime.mutableIntStateOf(-1)
    private var sampleJob: kotlinx.coroutines.Job? = null

    override fun downloadTimbreModel() {
        lifecycleScope.launch {
            runCatching { com.allfiction.app.voice.Timbre.downloadModel(this@MainActivity) }
                .onSuccess { toast("음색 모델을 받았어요") }
                .onFailure { toast("음색 모델 받기 실패: ${it.message}") }
        }
    }

    override fun setTimbreEnabled(on: Boolean) = com.allfiction.app.voice.Timbre.setEnabled(this, on)

    override fun playVoiceSample(index: Int, withTimbre: Boolean, radio: Boolean) {
        val line = com.allfiction.app.voice.VoiceSamples.lines.getOrNull(index) ?: return
        stopVoiceSample()
        samplePlaying.intValue = index
        sampleJob = lifecycleScope.launch {
            val s = settings.current
            val engine = pipeline.voiceEngine(s.mix.voiceProfileId)
            (engine as? FilteredFreeTtsEngine)?.useTimbre = withTimbre
            val mix = if (radio) s.mix else s.mix.copy(radioFilterMix = 0f)
            val r = runCatching { engine.synthesize(line.text, line.emotion, mix) }
            (engine as? FilteredFreeTtsEngine)?.shutdown()
            r.onSuccess { f ->
                previewPlayer?.release()
                previewPlayer = MediaPlayer().apply {
                    setDataSource(f.absolutePath)
                    setOnCompletionListener { it.release(); f.delete(); previewPlayer = null; samplePlaying.intValue = -1 }
                    prepare()
                    start()
                }
            }.onFailure {
                samplePlaying.intValue = -1
                toast("보이스 합성 실패: ${it.message}")
            }
        }
    }

    override fun stopVoiceSample() {
        sampleJob?.cancel(); sampleJob = null
        runCatching { previewPlayer?.stop() }
        previewPlayer?.release(); previewPlayer = null
        samplePlaying.intValue = -1
    }

    // ───────── 목소리 수집 · 웹앱 ─────────

    /** 다음 수집이 소리를 받을 앱 (null = 모든 앱) */
    private var pendingVoiceSource: String? = null

    override fun startVoiceCollect() = beginVoiceCollect(null)

    override fun startFloCollect() {
        val installed = runCatching { packageManager.getApplicationInfo(VoiceCollectService.FLO_PACKAGE, 0) }.isSuccess
        if (!installed) { toast("FLO 앱이 이 폰에 없어요."); return }
        beginVoiceCollect(VoiceCollectService.FLO_PACKAGE)
    }

    private fun beginVoiceCollect(source: String?) {
        pendingVoiceSource = source
        if (CaptureBus.state.value.running) {
            toast("게임 캡처 중에는 목소리 수집을 할 수 없어요. 캡처를 먼저 끝내 주세요.")
            return
        }
        VoiceCollectBus.update { it.copy(warning = null) }
        val p = PermissionStatus.check(this)
        if (!p.recordAudio || !p.notifications) {
            voiceAfterPermissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
        } else {
            launchVoiceConsent()
        }
    }

    private fun launchVoiceConsent() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        voiceProjectionLauncher.launch(mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()))
    }

    override fun stopVoiceCollect() {
        startService(VoiceCollectService.stopIntent(this))
    }

    override fun importVoiceFiles() {
        audioImportLauncher.launch("audio/*")
    }

    private fun importVoiceFrom(uris: List<Uri>) {
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) {
                val dir = AppPaths(this@MainActivity).collectVoice
                var count = 0
                uris.forEachIndexed { i, uri ->
                    val ext = contentResolver.getType(uri)?.let { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
                        ?.takeIf { it in CloudSync.AUDIO_EXT } ?: "m4a"
                    val out = java.io.File(dir, "voice_import_${System.currentTimeMillis()}_$i.$ext")
                    runCatching {
                        contentResolver.openInputStream(uri)?.use { inp -> out.outputStream().use { inp.copyTo(it) } }
                        count++
                    }.onFailure { out.delete() }
                }
                count
            }
            toast("목소리 파일 ${n}개를 웹앱으로 보낼 목록에 넣었어요.")
            cloudSync.refreshStatus()
            PipelineScheduler.enqueueCloudSync(this@MainActivity)
        }
    }

    override fun syncWebApp() {
        cloudSync.refreshStatus("주고받는 중…")
        PipelineScheduler.enqueueCloudSync(this)
    }

    override fun exportCollected() {
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) { cloudSync.exportToDownloads() }
            cloudSync.refreshStatus("Download/ALLFiction/collect 로 ${n}개 내보냈어요.")
        }
    }

    override fun rerender(clip: ClipEntity, sameRecipe: Boolean) {
        lifecycleScope.launch {
            val created = withContext(Dispatchers.IO) { com.allfiction.app.render.RecipeStore(this@MainActivity).queueRerender(clip, sameRecipe) }
            if (created == null) {
                toast("원본 하이라이트가 이미 지워져서 다시 만들 수 없어요.")
            } else {
                toast(if (sameRecipe) "같은 대본으로 다시 렌더할게요." else "지금 설정으로 새로 렌더할게요.")
                PipelineScheduler.enqueueRender(this@MainActivity)
            }
        }
    }

    override fun connectTikTok() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, tiktokAuth.authorizeUrl()))
            integration.value = integration.value.copy(tiktokMessage = "브라우저에서 TikTok 로그인·승인 후 앱으로 돌아와요…")
        } catch (e: ActivityNotFoundException) {
            toast("브라우저를 열 수 없어요.")
        }
    }

    override fun disconnectTikTok() {
        tiktokAuth.disconnect()
        integration.value = integration.value.copy(tiktokMessage = "TikTok 연결을 해제했어요.")
    }

    override fun shareToTikTok(clip: ClipEntity) {
        val file = clip.renderedPath?.let { File(it) }?.takeIf { it.exists() } ?: return toast("완성본 파일이 없어요. ‘다시 만들기’로 만들어 주세요.")
        // TikTok 초안엔 문구가 안 붙어서 클립보드에 복사해 둡니다
        val caption = com.allfiction.app.upload.TikTokCaption.build(clip.title ?: "", settings.current.world.hashtags)
        getSystemService(android.content.ClipboardManager::class.java)
            .setPrimaryClip(android.content.ClipData.newPlainText("ALL Fiction 문구", caption))
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val tiktok = listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill").firstOrNull {
            runCatching { packageManager.getPackageInfo(it, 0) }.isSuccess
        }
        try {
            if (tiktok != null) startActivity(Intent(send).setPackage(tiktok))
            else startActivity(Intent.createChooser(send, "공유할 앱"))
            toast("문구를 복사했어요. TikTok 에서 붙여넣고 ‘AI 생성 콘텐츠’ 표시를 켜 주세요.")
        } catch (e: ActivityNotFoundException) {
            startActivity(Intent.createChooser(send, "공유할 앱"))
        }
    }

    override fun connectYouTube() {
        lifecycleScope.launch {
            try {
                val code = youtubeAuth.startDeviceFlow()
                integration.value = integration.value.copy(
                    userCode = code.userCode, verificationUrl = code.verificationUrl,
                    youtubeMessage = "브라우저에서 승인할 때까지 기다리는 중…",
                )
                val ok = youtubeAuth.pollForToken(code)
                integration.value = integration.value.copy(
                    userCode = null, verificationUrl = null,
                    youtubeMessage = if (ok) "YouTube 연결 완료! 이제 렌더된 쇼츠가 비공개로 올라가요." else "시간이 지나 코드가 만료됐어요. 다시 눌러 주세요.",
                )
                if (ok) PipelineScheduler.enqueueUpload(this@MainActivity)
            } catch (e: Exception) {
                integration.value = integration.value.copy(userCode = null, verificationUrl = null, youtubeMessage = "연결 실패: ${e.message}")
            }
        }
    }

    override fun disconnectYouTube() {
        youtubeAuth.disconnect()
        integration.value = integration.value.copy(youtubeMessage = "연결을 해제했어요.")
    }

    override fun syncTrends() {
        lifecycleScope.launch {
            integration.value = integration.value.copy(trendMessage = "동기화 중…")
            val msg = runCatching { TrendSyncManager(this@MainActivity).sync() }.getOrElse { "실패: ${it.message}" }
            integration.value = integration.value.copy(trendMessage = msg)
        }
    }

    override fun runPipelineNow() {
        PipelineScheduler.enqueueRender(this)
        PipelineScheduler.enqueueUpload(this)
        toast("렌더·업로드를 예약했어요.")
    }

    override fun retryFailed() {
        lifecycleScope.launch {
            val dao = db.clipDao()
            val failed = dao.byState(ClipState.FAILED)
            failed.forEach { c ->
                // 렌더 파일이 남아 있으면 업로드만 다시, 아니면 렌더부터 다시
                if (c.renderedPath?.let { File(it).exists() } == true) {
                    dao.update(c.copy(state = ClipState.RETRY_QUEUE, attempts = 0, notBeforeMs = 0, updatedAt = System.currentTimeMillis()))
                } else {
                    dao.update(c.copy(state = ClipState.PENDING, attempts = 0, updatedAt = System.currentTimeMillis()))
                }
            }
            PipelineScheduler.enqueueRender(this@MainActivity)
            PipelineScheduler.enqueueUpload(this@MainActivity)
            toast("실패 ${failed.size}개를 다시 시도해요.")
        }
    }
}
