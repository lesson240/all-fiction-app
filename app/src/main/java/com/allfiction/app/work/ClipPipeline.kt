package com.allfiction.app.work

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.allfiction.app.assets.AssetLibrary
import com.allfiction.app.core.AppPaths
import com.allfiction.app.core.SettingsStore
import com.allfiction.app.creative.ScriptRequest
import com.allfiction.app.creative.ShortsFormat
import com.allfiction.app.creative.VoiceProfileEngine
import com.allfiction.app.creative.VoiceProfiles
import com.allfiction.app.data.AppDatabase
import com.allfiction.app.data.ClipEntity
import com.allfiction.app.data.ClipState
import com.allfiction.app.render.CyberpunkMedia3Renderer
import com.allfiction.app.render.LocalVisualAssetGenerator
import com.allfiction.app.render.RenderPausedException
import com.allfiction.app.script.GeminiScriptGenerator
import com.allfiction.app.script.OfflineTemplateScriptGenerator
import com.allfiction.app.script.SituationClassifier
import com.allfiction.app.trend.TrendSyncManager
import com.allfiction.app.voice.FilteredFreeTtsEngine
import com.allfiction.app.voice.LearnedStyleVoiceEngine
import java.io.File
import com.allfiction.app.data.fileName
import com.allfiction.app.cloud.CloudSync
import com.allfiction.app.render.RecipeStore
import com.allfiction.app.render.RenderRecipe

/**
 * 클립 1개를 렌더합니다: 상황 추정 → 트렌드 선택(훅·연출·BGM) → 대본 → 보이스 → 영상 렌더 → DB 갱신.
 * RenderWorker(게임 후 일괄 처리)와 보이스 미리 듣기 등에서 같이 씁니다.
 */
class ClipPipeline(context: Context) {
    private val appContext = context.applicationContext
    private val settings = SettingsStore.get(appContext)
    private val dao = AppDatabase.get(appContext).clipDao()
    private val paths = AppPaths(appContext)
    private val recipes = RecipeStore(appContext)
    private val assets = AssetLibrary(appContext)
    private val trends = TrendSyncManager(appContext)
    private val renderer = CyberpunkMedia3Renderer(appContext)

    fun voiceEngine(profileId: String): VoiceProfileEngine =
        if (profileId == VoiceProfiles.LEARNED_STYLE) LearnedStyleVoiceEngine(appContext) else FilteredFreeTtsEngine(appContext)

    /**
     * PENDING 클립 하나를 렌더합니다.
     * @throws RenderPausedException 배터리·발열로 미뤄야 할 때 (상태는 PENDING 으로 되돌려 둠)
     */
    suspend fun renderOne(clip: ClipEntity, onProgress: (Int) -> Unit = {}): ClipEntity {
        check(dao.compareAndSetState(clip.id, ClipState.PENDING, ClipState.IN_PROGRESS, System.currentTimeMillis()) == 1) {
            "다른 작업이 이미 처리 중이에요"
        }
        val raw = clip.rawPath?.let { File(it) }
        if (raw == null || !raw.exists()) {
            dao.update(clip.copy(state = ClipState.FAILED, lastError = "원본 파일이 없어요", updatedAt = System.currentTimeMillis()))
            error("원본 파일이 없어요")
        }
        val s = settings.current
        // '같은 레시피로 다시 만들기'면 저장해 둔 선택을 그대로 씁니다 (대본·목소리 설정·연출·BGM·씨앗)
        val forced = recipes.takeForced(clip.fileName)
        val voice = voiceEngine((forced?.mix ?: s.mix).voiceProfileId)
        try {
            var formatItem: com.allfiction.app.trend.TrendItem? = null
            var hookItem: com.allfiction.app.trend.TrendItem? = null
            var bgmItemId: String? = null
            val world: com.allfiction.app.creative.CharacterWorldConfig
            val mix: com.allfiction.app.creative.AudioMixConfig
            val format: ShortsFormat
            val situation: com.allfiction.app.creative.SituationTag
            val script: com.allfiction.app.creative.GeneratedScript
            val bgmTrack: String?
            val seed: Int
            if (forced != null) {
                world = forced.world; mix = forced.mix; format = forced.format; situation = forced.situation
                script = forced.script; bgmTrack = forced.bgmTrackId; seed = forced.seed
                bgmItemId = bgmTrack?.let { "bgm_$it" }
            } else {
                // 자가 학습 선택 (ε=0.25)
                val bgmTracks = assets.summary().bgmTracks
                trends.ensureBgmItems(bgmTracks)
                formatItem = trends.select(TrendSyncManager.CAT_FORMAT)
                format = runCatching { ShortsFormat.valueOf(formatItem?.payload?.optString("format") ?: "") }
                    .getOrDefault(ShortsFormat.AI_DRAMA)
                hookItem = trends.select(TrendSyncManager.CAT_HOOK)
                // 사용자가 고른 BGM 이 있으면 그걸, 아니면 트렌드에서
                bgmTrack = s.mix.bgmTrackId.takeIf { it in bgmTracks }
                    ?: trends.select(TrendSyncManager.CAT_BGM, bgmTracks.toSet())?.payload?.optString("track")
                    ?: bgmTracks.firstOrNull()
                bgmItemId = bgmTrack?.let { "bgm_$it" }

                situation = SituationClassifier.classify(clip.intensityScore, clip.mergedPeakCount)
                val episode = if (clip.isTestRender) 0 else settings.nextEpisode()
                val request = ScriptRequest(s.world, situation, format, clip.intensityScore, hookItem?.itemId, episode)
                val offline = OfflineTemplateScriptGenerator()
                val generated = GeminiScriptGenerator(s.geminiApiKey, s.geminiModel, offline).generate(request)
                // 트렌드 훅 문구가 있으면 타이틀·상단 훅으로 사용
                val hi = hookItem
                script = hi?.text()?.takeIf { it.isNotBlank() }?.let { raw ->
                    val hook = OfflineTemplateScriptGenerator.fill(raw, s.world)
                    generated.copy(hookText = hook, title = OfflineTemplateScriptGenerator.titleFor(request, hook), hookId = hi.itemId)
                } ?: generated
                world = s.world
                mix = s.mix.copy(bgmTrackId = bgmTrack ?: s.mix.bgmTrackId)
                seed = clip.id.toInt()
            }

            val out = File(paths.renderedClips, clip.fileName)
            renderer.render(
                CyberpunkMedia3Renderer.Request(
                    rawFile = raw,
                    world = world,
                    mix = mix,
                    format = format,
                    situation = situation,
                    script = script,
                    bgmTrackId = bgmTrack,
                    output = out,
                    seed = seed,
                ),
                voice,
                LocalVisualAssetGenerator(assets),
                onProgress,
            )
            val updated = clip.copy(
                state = if (clip.isTestRender) ClipState.TEST_DONE else ClipState.RENDERED,
                renderedPath = out.absolutePath,
                title = script.title,
                situationTag = situation.name,
                emotionTone = script.lines.firstOrNull()?.emotion?.name,
                hookId = script.hookId,
                bgmId = bgmItemId,
                formatId = formatItem?.itemId,
                lastError = null,
                updatedAt = System.currentTimeMillis(),
            )
            dao.update(updated)
            // 다시 만들 때 쓸 레시피 저장 (폰 + 드라이브 recipes/)
            runCatching {
                recipes.save(RenderRecipe(
                    clipFile = clip.fileName, createdAt = System.currentTimeMillis(), world = world, mix = mix,
                    format = format, situation = situation, script = script, bgmTrackId = bgmTrack, seed = seed,
                    characterName = CloudSync.status.value.characterName ?: world.characterCodename,
                    voiceProfileName = CloudSync.status.value.voiceProfileName,
                    appVersion = com.allfiction.app.BuildConfigCompat.versionName(appContext),
                ))
            }.onFailure { Log.w("ClipPipeline", "recipe", it) }
            listOfNotNull(hookItem?.itemId, formatItem?.itemId, bgmItemId).forEach { runCatching { trends.recordImpression(it) } }
            if (clip.isTestRender) saveToGallery(out)
            if (!clip.isTestRender && s.collectChampionFrames) collectChampionFrames(clip, raw)
            return updated
        } catch (e: RenderPausedException) {
            dao.compareAndSetState(clip.id, ClipState.IN_PROGRESS, ClipState.PENDING, System.currentTimeMillis())
            throw e
        } catch (e: Exception) {
            Log.e("ClipPipeline", "render ${clip.fileName}", e)
            val attempts = clip.attempts + 1
            val next = if (attempts >= MAX_ATTEMPTS) ClipState.FAILED else ClipState.PENDING
            dao.update(clip.copy(state = next, attempts = attempts, lastError = e.message?.take(300), updatedAt = System.currentTimeMillis()))
            throw e
        } finally {
            (voice as? FilteredFreeTtsEngine)?.shutdown()
            // 음색 모델이 잡고 있던 메모리도 렌더가 끝나면 놓아 줌
            com.allfiction.app.voice.Timbre.release()
        }
    }

    /** 테스트 렌더 결과를 갤러리(동영상/ALLFiction)에 복사 */
    /** 판마다 1번, 내 챔피언 프레임 3장을 뽑아 웹앱으로 보낼 준비 (가벼운 작업, 실패해도 렌더에는 영향 없음) */
    private fun collectChampionFrames(clip: ClipEntity, raw: File) {
        val prefs = appContext.getSharedPreferences("champion_frames", Context.MODE_PRIVATE)
        val done = prefs.getStringSet("matches", emptySet()).orEmpty()
        if (clip.matchId in done) return
        val files = runCatching {
            com.allfiction.app.collect.ChampionFrameExtractor.extract(raw, peakUs = 0, outDir = paths.collectFrames, baseName = "frame_${clip.matchId}")
        }.getOrDefault(emptyList())
        if (files.isEmpty()) return
        prefs.edit().putStringSet("matches", (done + clip.matchId).toList().takeLast(50).toSet()).apply()
        com.allfiction.app.work.PipelineScheduler.enqueueCloudSync(appContext)
    }

    fun saveToGallery(file: File, displayName: String = "ALLFiction_test_${System.currentTimeMillis()}.mp4"): String? = try {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ALLFiction")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = appContext.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: error("갤러리 항목 생성 실패")
        resolver.openOutputStream(uri)?.use { os -> file.inputStream().use { it.copyTo(os) } }
        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        "Movies/ALLFiction"
    } catch (e: Exception) {
        Log.w("ClipPipeline", "gallery", e)
        null
    }

    companion object {
        const val MAX_ATTEMPTS = 3
    }
}
