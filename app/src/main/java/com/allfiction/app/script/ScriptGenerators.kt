package com.allfiction.app.script

import android.util.Log
import com.allfiction.app.creative.CharacterWorldConfig
import com.allfiction.app.creative.EmotionTone
import com.allfiction.app.creative.GeneratedScript
import com.allfiction.app.creative.ScriptGenerator
import com.allfiction.app.creative.ScriptLine
import com.allfiction.app.creative.ScriptRequest
import com.allfiction.app.creative.ShortsFormat
import com.allfiction.app.creative.SituationTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random

/** 상황 태그 · 감정 추정 (피크 강도와 병합 횟수 기반) */
object SituationClassifier {
    fun classify(intensity: Float, mergedPeaks: Int): SituationTag = when {
        mergedPeaks >= 4 -> SituationTag.TEAMFIGHT
        intensity >= 0.8f -> SituationTag.MULTI_KILL
        mergedPeaks >= 2 && intensity >= 0.6f -> SituationTag.CLUTCH
        intensity < 0.45f -> SituationTag.FAIL
        else -> SituationTag.OBJECTIVE
    }

    fun emotionFor(tag: SituationTag, format: ShortsFormat): EmotionTone = when {
        format == ShortsFormat.AI_MEME && tag == SituationTag.FAIL -> EmotionTone.FRUSTRATED
        format == ShortsFormat.AI_MEME -> EmotionTone.MOCKING
        tag == SituationTag.MULTI_KILL || tag == SituationTag.TEAMFIGHT -> EmotionTone.TRIUMPHANT
        tag == SituationTag.CLUTCH -> EmotionTone.TENSE
        else -> EmotionTone.COLD
    }
}

/** 네트워크 없이 동작하는 템플릿 대본 (항상 성공) */
class OfflineTemplateScriptGenerator(private val random: Random = Random.Default) : ScriptGenerator {

    override suspend fun generate(request: ScriptRequest): GeneratedScript {
        val w = request.world
        val emotion = SituationClassifier.emotionFor(request.situation, request.format)
        val hook = fill(pick(hooks(request.situation)), w)
        val lines = when (request.format) {
            ShortsFormat.AI_DRAMA -> listOf(
                ScriptLine(fill(pick(dramaOpen[request.situation]!!), w), emotion, ScriptLine.Slot.OPENING),
                ScriptLine(fill(pick(dramaClose[request.situation]!!), w), EmotionTone.COLD, ScriptLine.Slot.CLOSING),
            )
            ShortsFormat.AI_MEME -> listOf(
                ScriptLine(fill(pick(memeReaction[request.situation]!!), w), emotion, ScriptLine.Slot.MID_REACTION),
                ScriptLine(fill(pick(memeEnd), w), emotion, ScriptLine.Slot.CLOSING),
            )
        }
        return GeneratedScript(
            title = titleFor(request, hook),
            hookText = hook,
            lines = lines,
            description = descriptionFor(request),
            hookId = request.hookId ?: "offline",
            fromFallback = true,
        )
    }

    private fun pick(list: List<String>) = list[random.nextInt(list.size)]

    private fun hooks(tag: SituationTag) = when (tag) {
        SituationTag.FAIL -> listOf("이건 내 잘못 아니다", "계산은 완벽했는데…")
        SituationTag.CLUTCH -> listOf("끝난 줄 알았지?", "체력 한 칸의 반격")
        else -> listOf("교전 개시", "아레나가 조용해졌다")
    }

    companion object {
        fun fill(t: String, w: CharacterWorldConfig) = t
            .replace("{codename}", w.characterCodename)
            .replace("{org}", w.organization)
            .replace("{city}", w.cityKeywords.firstOrNull() ?: "네온 시티")

        fun titleFor(r: ScriptRequest, hook: String): String =
            "[EP.${r.episodeNumber}] $hook | ${r.world.characterCodename}".take(95)

        fun descriptionFor(r: ScriptRequest): String = buildString {
            appendLine(r.world.synopsis)
            appendLine()
            appendLine("에피소드 ${r.episodeNumber} · ${r.situation.label}")
            appendLine("※ 와일드 리프트 플레이 영상에 AI 보이스와 AI 생성 이미지를 더한 픽션 연출입니다.")
            appendLine()
            append(r.world.hashtags.joinToString(" "))
        }

        private val dramaOpen = mapOf(
            SituationTag.MULTI_KILL to listOf("{codename}, 목표 다수 포착.", "여기는 {codename}. 정리 들어간다."),
            SituationTag.TEAMFIGHT to listOf("전원 교전. {org}, 버텨.", "아레나 중앙, 전면전이다."),
            SituationTag.CLUTCH to listOf("혼자 남았다. 그래도 간다.", "체력 경고… 무시한다."),
            SituationTag.OBJECTIVE to listOf("목표물 확보까지 십 초.", "{city}, 작전 지역 진입."),
            SituationTag.FAIL to listOf("계획대로… 였어야 했다.", "통신 불량. 아니, 내 실수다."),
        )
        private val dramaClose = mapOf(
            SituationTag.MULTI_KILL to listOf("기록해 둬. 오늘 밤은 내 거다.", "다음 목표로 이동한다."),
            SituationTag.TEAMFIGHT to listOf("{org}는 무너지지 않는다.", "아레나는 다시 조용해졌다."),
            SituationTag.CLUTCH to listOf("살아남는 게 실력이다.", "끝났다고 한 놈, 나와."),
            SituationTag.OBJECTIVE to listOf("목표 확보. 철수한다.", "{city}의 밤이 바뀌었다."),
            SituationTag.FAIL to listOf("이 기록은… 삭제해 줘.", "다음엔 다르다. 아마도."),
        )
        private val memeReaction = mapOf(
            SituationTag.MULTI_KILL to listOf("어? 이게 다 잡혀?", "내가 했지만 나도 놀랐다."),
            SituationTag.TEAMFIGHT to listOf("누가 한타 열자고 했냐?", "일단 들어가고 생각하자."),
            SituationTag.CLUTCH to listOf("한 칸 남았는데 왜 이겨?", "포기란 기능은 없습니다."),
            SituationTag.OBJECTIVE to listOf("용은 내가 먹는다니까?", "스틸 아니고 작전입니다."),
            SituationTag.FAIL to listOf("방금 그거… 못 본 걸로.", "아니 렉이었다고!"),
        )
        private val memeEnd = listOf("이게 {codename}의 일상이다.", "시스템 정상. 아마도.", "다음 판에서 보자.")
    }
}

/**
 * Gemini 무료 티어 대본 생성기. API 키가 없거나 실패하면 [fallback] 으로 넘어갑니다.
 * 대사 길이는 자막 한 줄(15~22자)에 맞추도록 요청합니다.
 */
class GeminiScriptGenerator(
    private val apiKey: String,
    private val model: String,
    private val fallback: OfflineTemplateScriptGenerator,
) : ScriptGenerator {

    override suspend fun generate(request: ScriptRequest): GeneratedScript {
        if (apiKey.isBlank()) return fallback.generate(request)
        return try {
            withContext(Dispatchers.IO) { callGemini(request) }
        } catch (e: Exception) {
            Log.w("GeminiScript", "실패 → 템플릿 폴백", e)
            fallback.generate(request)
        }
    }

    private fun callGemini(r: ScriptRequest): GeneratedScript {
        val w = r.world
        val slots = if (r.format == ShortsFormat.AI_DRAMA) "opening(0~3초 오프닝 대사), closing(22초 이후 마무리 독백)"
        else "mid(결정적 순간 직후 리액션 밈 대사), closing(엔딩 밈 자막)"
        val prompt = """
            너는 실사 사이버펑크 SF 쇼츠의 대본 작가다. 와일드 리프트 플레이 하이라이트(${r.situation.label}) 위에 얹을 한국어 대사를 쓴다.
            세계관: 코드네임 ${w.characterCodename}, 조직 ${w.organization}, 배경 ${w.cityKeywords.joinToString()}, 성격 ${w.personality}.
            형식: ${r.format.label}. 필요한 대사: $slots.
            규칙: 각 대사는 15~22자, 실존 인물·실제 게임 캐릭터 이름 금지, 욕설 금지, 매번 표현을 새롭게.
            ${r.hookId?.let { "참고 훅 문구 ID: $it" } ?: ""}
            JSON 으로만 답해: {"hook":"상단 타이틀 12자 이내","lines":{"opening":"","mid":"","closing":""}}
        """.trimIndent()
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json").put("temperature", 1.0))
        val conn = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .openConnection() as HttpURLConnection
        val text = try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("x-goog-api-key", apiKey)
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (conn.responseCode !in 200..299) error("Gemini HTTP ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val part = JSONObject(text).getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
        val json = JSONObject(part.trim().removePrefix("```json").removeSuffix("```").trim())
        val lines = json.getJSONObject("lines")
        val emotion = SituationClassifier.emotionFor(r.situation, r.format)
        fun line(key: String, slot: ScriptLine.Slot, e: EmotionTone) =
            lines.optString(key).trim().takeIf { it.isNotEmpty() }?.let { ScriptLine(it.take(30), e, slot) }
        val scriptLines = if (r.format == ShortsFormat.AI_DRAMA) {
            listOfNotNull(line("opening", ScriptLine.Slot.OPENING, emotion), line("closing", ScriptLine.Slot.CLOSING, EmotionTone.COLD))
        } else {
            listOfNotNull(line("mid", ScriptLine.Slot.MID_REACTION, emotion), line("closing", ScriptLine.Slot.CLOSING, emotion))
        }
        require(scriptLines.size == 2) { "대사 누락" }
        val hook = json.optString("hook").ifBlank { "교전 개시" }.take(20)
        return GeneratedScript(
            title = OfflineTemplateScriptGenerator.titleFor(r, hook),
            hookText = hook,
            lines = scriptLines,
            description = OfflineTemplateScriptGenerator.descriptionFor(r),
            hookId = r.hookId ?: "gemini",
            fromFallback = false,
        )
    }
}
