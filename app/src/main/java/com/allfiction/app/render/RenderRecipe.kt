package com.allfiction.app.render

import com.allfiction.app.cloud.CloudSync
import com.allfiction.app.creative.AudioMixConfig
import com.allfiction.app.creative.CharacterWorldConfig
import com.allfiction.app.creative.EmotionTone
import com.allfiction.app.creative.GeneratedScript
import com.allfiction.app.creative.ScriptLine
import com.allfiction.app.creative.ShortsFormat
import com.allfiction.app.creative.SituationTag
import org.json.JSONArray
import org.json.JSONObject

/**
 * 렌더 레시피: 완성본을 다시 만들 때 필요한 모든 선택(대본·목소리 설정·세계관·연출·BGM·난수 씨앗).
 *
 * 완성본 영상은 플랫폼(유튜브·틱톡)에 맡기고, 폰에는 원본 하이라이트(보관 기간 동안)와 이 작은 JSON 만 남깁니다.
 * 플랫폼에서 압축된 영상을 내려받아 고치는 대신, 원본 + 레시피로 화질 손실 없이 다시 렌더합니다.
 * 레시피는 드라이브 `ALL Fiction/recipes` 에도 올라가 웹앱에서 볼 수 있습니다 (수 KB).
 */
data class RenderRecipe(
    val clipFile: String,
    val createdAt: Long,
    val world: CharacterWorldConfig,
    val mix: AudioMixConfig,
    val format: ShortsFormat,
    val situation: SituationTag,
    val script: GeneratedScript,
    val bgmTrackId: String?,
    val seed: Int,
    val characterName: String?,
    val voiceProfileName: String?,
    val youtubeVideoId: String? = null,
    val tiktokPublishId: String? = null,
    val appVersion: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("schema", 1)
        .put("clipFile", clipFile)
        .put("createdAt", createdAt)
        .put("world", JSONObject()
            .put("presetId", world.presetId).put("characterCodename", world.characterCodename)
            .put("organization", world.organization).put("cityKeywords", JSONArray(world.cityKeywords))
            .put("personality", world.personality).put("synopsis", world.synopsis).put("hashtags", JSONArray(world.hashtags)))
        .put("mix", JSONObject()
            .put("voiceProfileId", mix.voiceProfileId).put("voiceSpeed", mix.voiceSpeed.toDouble())
            .put("voicePitch", mix.voicePitch.toDouble()).put("radioFilterMix", mix.radioFilterMix.toDouble())
            .put("bgmTrackId", mix.bgmTrackId).put("bgmBaseVolume", mix.bgmBaseVolume.toDouble())
            .put("duckingAttenuation", mix.duckingAttenuation.toDouble()).put("gameAudioVolume", mix.gameAudioVolume.toDouble())
            .put("targetLufs", mix.targetLufs.toDouble()))
        .put("format", format.name)
        .put("situation", situation.name)
        .put("script", JSONObject()
            .put("title", script.title).put("hookText", script.hookText).put("description", script.description)
            .put("hookId", script.hookId).put("fromFallback", script.fromFallback)
            .put("lines", JSONArray().apply {
                script.lines.forEach { put(JSONObject().put("text", it.text).put("emotion", it.emotion.name).put("slot", it.slot.name)) }
            }))
        .put("bgmTrackId", bgmTrackId)
        .put("seed", seed)
        .put("characterName", characterName)
        .put("voiceProfileName", voiceProfileName)
        .put("youtubeVideoId", youtubeVideoId)
        .put("tiktokPublishId", tiktokPublishId)
        .put("appVersion", appVersion)

    companion object {
        fun fromJson(o: JSONObject): RenderRecipe {
            val m = o.getJSONObject("mix")
            val d = AudioMixConfig()
            val s = o.getJSONObject("script")
            val lines = s.optJSONArray("lines") ?: JSONArray()
            return RenderRecipe(
                clipFile = o.getString("clipFile"),
                createdAt = o.optLong("createdAt"),
                world = CloudSync.parseWorld(o.getJSONObject("world")),
                mix = AudioMixConfig(
                    voiceProfileId = m.optString("voiceProfileId", d.voiceProfileId),
                    voiceSpeed = m.optDouble("voiceSpeed", d.voiceSpeed.toDouble()).toFloat(),
                    voicePitch = m.optDouble("voicePitch", d.voicePitch.toDouble()).toFloat(),
                    radioFilterMix = m.optDouble("radioFilterMix", d.radioFilterMix.toDouble()).toFloat(),
                    bgmTrackId = m.optString("bgmTrackId", d.bgmTrackId),
                    bgmBaseVolume = m.optDouble("bgmBaseVolume", d.bgmBaseVolume.toDouble()).toFloat(),
                    duckingAttenuation = m.optDouble("duckingAttenuation", d.duckingAttenuation.toDouble()).toFloat(),
                    gameAudioVolume = m.optDouble("gameAudioVolume", d.gameAudioVolume.toDouble()).toFloat(),
                    targetLufs = m.optDouble("targetLufs", d.targetLufs.toDouble()).toFloat(),
                ).normalized(),
                format = runCatching { ShortsFormat.valueOf(o.getString("format")) }.getOrDefault(ShortsFormat.AI_DRAMA),
                situation = runCatching { SituationTag.valueOf(o.getString("situation")) }.getOrDefault(SituationTag.TEAMFIGHT),
                script = GeneratedScript(
                    title = s.optString("title"),
                    hookText = s.optString("hookText"),
                    lines = (0 until lines.length()).map { i ->
                        val l = lines.getJSONObject(i)
                        ScriptLine(
                            l.optString("text"),
                            runCatching { EmotionTone.valueOf(l.optString("emotion")) }.getOrDefault(EmotionTone.entries.first()),
                            runCatching { ScriptLine.Slot.valueOf(l.optString("slot")) }.getOrDefault(ScriptLine.Slot.MID_REACTION),
                        )
                    },
                    description = s.optString("description"),
                    hookId = s.optString("hookId"),
                    fromFallback = s.optBoolean("fromFallback"),
                ),
                bgmTrackId = o.optString("bgmTrackId").takeIf { it.isNotBlank() && it != "null" },
                seed = o.optInt("seed"),
                characterName = o.optString("characterName").takeIf { it.isNotBlank() && it != "null" },
                voiceProfileName = o.optString("voiceProfileName").takeIf { it.isNotBlank() && it != "null" },
                youtubeVideoId = o.optString("youtubeVideoId").takeIf { it.isNotBlank() && it != "null" },
                tiktokPublishId = o.optString("tiktokPublishId").takeIf { it.isNotBlank() && it != "null" },
                appVersion = o.optString("appVersion"),
            )
        }
    }
}
