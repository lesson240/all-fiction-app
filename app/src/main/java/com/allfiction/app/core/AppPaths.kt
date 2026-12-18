package com.allfiction.app.core

import android.content.Context
import java.io.File

const val WILD_RIFT_PACKAGE = "com.riotgames.league.wildrift"

/** 앱 내부 폴더 구조 (03 명세 2장의 assets/ 규격 그대로) */
class AppPaths(context: Context) {
    private val root: File = context.applicationContext.filesDir
    private val cache: File = context.applicationContext.cacheDir

    val assets = File(root, "assets")
    val characters = File(assets, "characters")
    val bgm = File(assets, "bgm")
    val sfx = File(assets, "sfx")
    val voiceSamples = File(assets, "voice_samples")

    /** 30초 원본 하이라이트 */
    val rawClips = File(root, "clips/raw")
    /** 렌더 완료 쇼츠 (업로드 후 삭제) */
    val renderedClips = File(root, "clips/rendered")
    /** 렌더 중간 파일 */
    val work = File(cache, "work")

    /** 웹앱으로 보낼 목소리 녹음 (업로드 후 삭제) */
    val collectVoice = File(root, "collect/voice")
    /** 웹앱으로 보낼 챔피언 프레임 (업로드 후 삭제) */
    val collectFrames = File(root, "collect/frames")
    /** 드라이브로 보낼 렌더 레시피 (업로드 후 삭제) */
    val collectRecipes = File(root, "collect/recipes")
    /** 웹앱에서 학습한 억양 설정 (있으면 voice_samples 분석보다 우선) */
    val voiceProfile = File(assets, "voice_profile.json")

    init {
        listOf(characters, bgm, sfx, voiceSamples, rawClips, renderedClips, work, collectVoice, collectFrames, collectRecipes).forEach { it.mkdirs() }
    }

    fun assetFolders(): List<Pair<String, File>> = listOf(
        "characters" to characters,
        "bgm" to bgm,
        "sfx" to sfx,
        "voice_samples" to voiceSamples,
    )
}
