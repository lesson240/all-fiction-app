package com.allfiction.app.trend

import android.content.Context
import android.util.Log
import com.allfiction.app.core.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random

/** 자가 학습 대상 항목 (훅 문구 · BGM · 연출 유형) */
data class TrendItem(
    val itemId: String,
    val category: String,
    val payload: JSONObject,
    val weight: Double = 1.0,
    val impressions: Int = 0,
    val active: Boolean = true,
) {
    fun text(): String = payload.optString("text")
}

/**
 * 트렌드 동기화 + Epsilon-Greedy(ε=0.25) 선택기.
 *
 * - 원격: Cloudflare R2 의 `trends.json`(공개 URL) + Supabase `nc_trend_weights` / `nc_clip_archives` (anon 키, REST)
 * - 로컬 폴백: 앱 내부 `trends_cache.json` + 내장 기본 항목. 네트워크가 없어도 그대로 동작합니다.
 * - 선택: 75% 는 가중치 최상위(활용), 25% 는 노출 5회 미만 항목 중 무작위(탐색)
 * - 보상(업로드 48시간 뒤): Reward = (조회수/채널 평균)×0.4 + (평균 시청 비율/100)×0.6, W = 0.8·W + 0.2·Reward
 */
class TrendSyncManager(context: Context, private val random: Random = Random.Default) {
    private val appContext = context.applicationContext
    private val settings = SettingsStore.get(appContext)
    private val cacheFile = File(appContext.filesDir, "trends_cache.json")
    private val lock = Any()

    companion object {
        private const val TAG = "TrendSync"
        const val EPSILON = 0.25
        const val EXPLORE_MAX_IMPRESSIONS = 5
        const val CAT_HOOK = "hook"
        const val CAT_BGM = "bgm"
        const val CAT_FORMAT = "format"

        val defaultItems: List<TrendItem> = listOf(
            hook("hook_reversal", "이 판, 끝난 줄 알았지?"),
            hook("hook_neon", "네온 아래서 판이 뒤집혔다"),
            hook("hook_engage", "{codename}, 교전 개시"),
            hook("hook_3sec", "3초 만에 끝난 한타"),
            hook("hook_notbug", "이건 버그가 아니라 실력이다"),
            hook("hook_report", "작전 보고: 아레나 장악"),
            hook("hook_glitch", "시스템 오류… 아니, {codename}다"),
            hook("hook_lastone", "마지막 한 명은 내가 맡는다"),
            TrendItem("format_drama", CAT_FORMAT, JSONObject().put("format", "AI_DRAMA"), weight = 1.0),
            TrendItem("format_meme", CAT_FORMAT, JSONObject().put("format", "AI_MEME"), weight = 0.9),
        )

        private fun hook(id: String, text: String) = TrendItem(id, CAT_HOOK, JSONObject().put("text", text))
    }

    // ─────────── 로컬 저장 ───────────

    fun items(): List<TrendItem> = synchronized(lock) {
        val cached = loadCache()
        val ids = cached.map { it.itemId }.toSet()
        cached + defaultItems.filter { it.itemId !in ids }
    }

    private fun loadCache(): List<TrendItem> = try {
        if (!cacheFile.exists()) emptyList() else parseItems(JSONArray(cacheFile.readText()))
    } catch (_: Exception) {
        emptyList()
    }

    private fun saveCache(list: List<TrendItem>) {
        val arr = JSONArray()
        list.forEach { arr.put(toJson(it)) }
        cacheFile.writeText(arr.toString())
    }

    private fun upsertLocal(item: TrendItem) = synchronized(lock) {
        val all = items().filter { it.itemId != item.itemId } + item
        saveCache(all)
    }

    // ─────────── 선택 (Epsilon-Greedy) ───────────

    /** [category] 에서 하나 고릅니다. [allowed] 가 있으면 그 안에서만 (예: 실제로 있는 BGM 파일) */
    fun select(category: String, allowed: Set<String>? = null): TrendItem? {
        val pool = items().filter { it.category == category && it.active }
            .filter { allowed == null || it.itemId in allowed || it.payload.optString("track") in allowed }
        if (pool.isEmpty()) return null
        return if (random.nextDouble() < EPSILON) {
            val fresh = pool.filter { it.impressions < EXPLORE_MAX_IMPRESSIONS }
            (fresh.ifEmpty { pool }).random(random)
        } else {
            val top = pool.maxOf { it.weight }
            pool.filter { it.weight >= top - 1e-9 }.random(random)
        }
    }

    /** BGM 트랙은 파일 이름이 곧 ID 이므로 없으면 로컬 항목을 만들어 둡니다. */
    fun ensureBgmItems(tracks: List<String>) {
        val have = items().filter { it.category == CAT_BGM }.map { it.payload.optString("track") }.toSet()
        tracks.filter { it !in have }.forEach {
            upsertLocal(TrendItem("bgm_$it", CAT_BGM, JSONObject().put("track", it)))
        }
    }

    suspend fun recordImpression(itemId: String) = withContext(Dispatchers.IO) {
        val item = items().firstOrNull { it.itemId == itemId } ?: return@withContext
        val next = item.copy(impressions = item.impressions + 1)
        upsertLocal(next)
        pushWeight(next)
    }

    /** 48시간 성과 반영 */
    suspend fun applyReward(itemId: String, reward: Double) = withContext(Dispatchers.IO) {
        val item = items().firstOrNull { it.itemId == itemId } ?: return@withContext
        val next = item.copy(weight = 0.8 * item.weight + 0.2 * reward)
        upsertLocal(next)
        pushWeight(next)
    }

    fun reward(views48h: Long, channelAvgViews: Double, avgViewPct: Double?): Double {
        val viewRatio = if (channelAvgViews > 0) views48h / channelAvgViews else 1.0
        // 평균 시청 비율은 YouTube Analytics 권한이 있어야 받을 수 있어 없으면 중립값 50% 로 둡니다
        val pct = (avgViewPct ?: 50.0).coerceIn(0.0, 100.0)
        return viewRatio.coerceIn(0.0, 5.0) * 0.4 + (pct / 100.0) * 0.6
    }

    // ─────────── 원격 동기화 ───────────

    /** @return 사용자에게 보여 줄 결과 문장 */
    suspend fun sync(): String = withContext(Dispatchers.IO) {
        val s = settings.current
        val msgs = ArrayList<String>()
        var merged = items()
        if (s.trendsJsonUrl.isNotBlank()) {
            try {
                val body = http("GET", s.trendsJsonUrl, null, emptyMap())
                val root = body.trim()
                val arr = if (root.startsWith("[")) JSONArray(root) else JSONObject(root).optJSONArray("items") ?: JSONArray()
                val remote = parseItems(arr)
                merged = mergeKeepLocalStats(merged, remote)
                msgs += "trends.json ${remote.size}개"
            } catch (e: Exception) {
                msgs += "trends.json 실패(${e.message}) → 로컬 사용"
            }
        }
        if (s.supabaseUrl.isNotBlank() && s.supabaseAnonKey.isNotBlank()) {
            try {
                val body = http("GET", "${s.supabaseUrl.trimEnd('/')}/rest/v1/nc_trend_weights?select=*&active=eq.true", null, supabaseHeaders())
                val remote = parseItems(JSONArray(body))
                merged = merged.filter { m -> remote.none { it.itemId == m.itemId } } + remote
                msgs += "Supabase 가중치 ${remote.size}개"
            } catch (e: Exception) {
                msgs += "Supabase 실패(${e.message}) → 로컬 사용"
            }
        }
        synchronized(lock) { saveCache(merged) }
        if (msgs.isEmpty()) "원격 주소가 없어 로컬 트렌드(${merged.size}개)만 사용해요." else msgs.joinToString(" · ")
    }

    /**
     * nc_clip_archives 에 업로드 기록을 남기거나(처음) 성과를 갱신합니다(48시간 뒤).
     * id 는 YouTube 영상 ID 로 만든 UUID 라서 같은 영상은 같은 행으로 합쳐집니다(upsert). 실패해도 무시.
     */
    suspend fun upsertArchive(row: JSONObject) = withContext(Dispatchers.IO) {
        val s = settings.current
        if (s.supabaseUrl.isBlank() || s.supabaseAnonKey.isBlank()) return@withContext
        runCatching {
            http("POST", "${s.supabaseUrl.trimEnd('/')}/rest/v1/nc_clip_archives?on_conflict=id", row.toString(),
                supabaseHeaders() + ("Prefer" to "resolution=merge-duplicates,return=minimal"))
        }.onFailure { Log.w(TAG, "archive", it) }
    }

    private fun pushWeight(item: TrendItem) {
        val s = settings.current
        if (s.supabaseUrl.isBlank() || s.supabaseAnonKey.isBlank()) return
        runCatching {
            val row = toJson(item).put("updated_at", java.time.Instant.now().toString())
            http("POST", "${s.supabaseUrl.trimEnd('/')}/rest/v1/nc_trend_weights?on_conflict=item_id", row.toString(),
                supabaseHeaders() + ("Prefer" to "resolution=merge-duplicates,return=minimal"))
        }.onFailure { Log.w(TAG, "pushWeight", it) }
    }

    private fun supabaseHeaders(): Map<String, String> {
        val key = settings.current.supabaseAnonKey
        return mapOf("apikey" to key, "Authorization" to "Bearer $key", "Content-Type" to "application/json")
    }

    private fun mergeKeepLocalStats(local: List<TrendItem>, remote: List<TrendItem>): List<TrendItem> {
        val byId = local.associateBy { it.itemId }.toMutableMap()
        remote.forEach { r ->
            val l = byId[r.itemId]
            // 원격에서 새 문구·활성 여부를 받되, 이 기기에서 쌓은 노출·가중치는 유지
            byId[r.itemId] = if (l == null) r else r.copy(weight = l.weight, impressions = l.impressions)
        }
        return byId.values.toList()
    }

    private fun parseItems(arr: JSONArray): List<TrendItem> = (0 until arr.length()).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        val id = o.optString("item_id").ifBlank { return@mapNotNull null }
        val payload = when (val p = o.opt("payload")) {
            is JSONObject -> p
            is String -> runCatching { JSONObject(p) }.getOrElse { JSONObject().put("text", p) }
            else -> JSONObject()
        }
        TrendItem(
            itemId = id,
            category = o.optString("category", CAT_HOOK),
            payload = payload,
            weight = o.optDouble("weight", 1.0),
            impressions = o.optInt("impressions", 0),
            active = o.optBoolean("active", true),
        )
    }

    private fun toJson(t: TrendItem) = JSONObject()
        .put("item_id", t.itemId)
        .put("category", t.category)
        .put("payload", t.payload)
        .put("weight", t.weight)
        .put("impressions", t.impressions)
        .put("active", t.active)

    private fun http(method: String, url: String, body: String?, headers: Map<String, String>): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) error("HTTP $code ${text.take(120)}")
            return text
        } finally {
            conn.disconnect()
        }
    }
}
