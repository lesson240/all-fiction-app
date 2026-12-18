package com.allfiction.app.render

import android.content.Context
import com.allfiction.app.core.AppPaths
import com.allfiction.app.data.AppDatabase
import com.allfiction.app.data.ClipEntity
import com.allfiction.app.data.ClipState
import com.allfiction.app.data.fileName
import org.json.JSONObject
import java.io.File

/**
 * 렌더 레시피 보관함.
 * - `recipes/<클립파일>.json` : 렌더할 때마다 저장
 * - `recipes/forced/<새 클립파일>.json` : '같은 레시피로 다시 만들기' 대기
 * - `collect/recipes/` : 드라이브 `recipes/` 로 올릴 것 (업로드 끝난 영상만)
 */
class RecipeStore(context: Context) {
    private val appContext = context.applicationContext
    private val paths = AppPaths(appContext)
    private val dir = File(appContext.filesDir, "recipes").apply { mkdirs() }
    private val forcedDir = File(dir, "forced").apply { mkdirs() }

    fun save(r: RenderRecipe) {
        File(dir, "${r.clipFile}.json").writeText(r.toJson().toString(2))
    }

    fun load(clipFile: String): RenderRecipe? =
        File(dir, "$clipFile.json").takeIf { it.exists() }?.let { runCatching { RenderRecipe.fromJson(JSONObject(it.readText())) }.getOrNull() }

    fun has(clipFile: String) = File(dir, "$clipFile.json").exists()

    /** 렌더러가 시작할 때 1번 꺼내 씁니다 */
    fun takeForced(clipFile: String): RenderRecipe? {
        val f = File(forcedDir, "$clipFile.json")
        if (!f.exists()) return null
        return runCatching { RenderRecipe.fromJson(JSONObject(f.readText())) }.getOrNull().also { f.delete() }
    }

    /** 업로드가 끝나면 영상 id 를 적어 드라이브로 보낼 목록에 넣습니다 */
    fun markPublished(clipFile: String, youtubeVideoId: String? = null, tiktokPublishId: String? = null) {
        val r = load(clipFile) ?: return
        val updated = r.copy(
            youtubeVideoId = youtubeVideoId ?: r.youtubeVideoId,
            tiktokPublishId = tiktokPublishId ?: r.tiktokPublishId,
        )
        save(updated)
        File(paths.collectRecipes, "recipe_${clipFile.removeSuffix(".mp4")}.json").writeText(updated.toJson().toString(2))
    }

    fun delete(clipFile: String) { File(dir, "$clipFile.json").delete() }

    /**
     * 원본 하이라이트로 다시 만들기 (새 클립 행을 만들어 렌더 대기열에 넣음).
     * @param sameRecipe true = 같은 대본·설정 그대로 (원본 화질로 재렌더), false = 지금 설정으로 새로 연출
     * @return 새 클립, 원본이 지워졌으면 null
     */
    suspend fun queueRerender(orig: ClipEntity, sameRecipe: Boolean): ClipEntity? {
        val raw = orig.rawPath?.let { File(it) }?.takeIf { it.exists() } ?: return null
        val dao = AppDatabase.get(appContext).clipDao()
        val now = System.currentTimeMillis()
        for (k in 1..50) {
            val candidate = ClipEntity(
                matchId = orig.matchId,
                timestampMs = orig.timestampMs + k,
                clipIdx = orig.clipIdx,
                intensityScore = orig.intensityScore,
                mergedPeakCount = orig.mergedPeakCount,
                state = ClipState.PENDING,
                rawPath = raw.absolutePath,
                isTestRender = false,
                createdAt = now,
                updatedAt = now,
            )
            val id = dao.insert(candidate)
            if (id <= 0) continue   // 이미 있는 번호
            val inserted = candidate.copy(id = id)
            if (sameRecipe) {
                val r = load(orig.fileName) ?: return inserted
                File(forcedDir, "${inserted.fileName}.json").writeText(r.copy(clipFile = inserted.fileName).toJson().toString())
            }
            return inserted
        }
        return null
    }
}
