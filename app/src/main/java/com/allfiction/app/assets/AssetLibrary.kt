package com.allfiction.app.assets

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.allfiction.app.core.AppPaths
import com.allfiction.app.creative.BackgroundPlate
import com.allfiction.app.creative.CameraAngle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 최초 1회 에셋 준비.
 * 사용자가 휴대폰 안의 폴더(예: 내 파일 > Documents > ALLFiction)를 고르면
 * 그 안의 characters / bgm / sfx / voice_samples 하위 폴더를 앱 내부로 복사합니다.
 */
class AssetLibrary(private val context: Context) {
    private val paths = AppPaths(context)

    data class Summary(
        val characterAngles: Set<CameraAngle>,
        val backgrounds: Set<BackgroundPlate>,
        val bgmTracks: List<String>,
        val sfx: List<String>,
        val voiceSamples: List<String>,
    ) {
        val missingAngles get() = CameraAngle.entries.toSet() - characterAngles
        val missingBackgrounds get() = BackgroundPlate.entries.toSet() - backgrounds
        val missingSfx get() = REQUIRED_SFX - sfx.toSet()
    }

    fun summary(): Summary {
        val chars = paths.characters.listFiles().orEmpty().map { it.nameWithoutExtension.lowercase() }.toSet()
        return Summary(
            characterAngles = CameraAngle.entries.filter { it.fileStem in chars }.toSet(),
            backgrounds = BackgroundPlate.entries.filter { it.fileStem in chars }.toSet(),
            bgmTracks = paths.bgm.listFiles().orEmpty().filter { it.isAudio() }.map { it.nameWithoutExtension }.sorted(),
            sfx = paths.sfx.listFiles().orEmpty().filter { it.isAudio() }.map { it.nameWithoutExtension }.sorted(),
            voiceSamples = paths.voiceSamples.listFiles().orEmpty().filter { it.isAudio() }.map { it.name }.sorted(),
        )
    }

    fun characterImage(angle: CameraAngle): File? = findImage(paths.characters, angle.fileStem)
    fun backgroundImage(bg: BackgroundPlate): File? = findImage(paths.characters, bg.fileStem)
    fun bgm(trackId: String): File? = findAudio(paths.bgm, trackId)
        ?: paths.bgm.listFiles().orEmpty().firstOrNull { it.isAudio() }
    fun sfx(name: String): File? = findAudio(paths.sfx, name)
    fun voiceSamples(): List<File> = paths.voiceSamples.listFiles().orEmpty().filter { it.isAudio() }

    /**
     * 선택한 폴더 트리에서 에셋을 복사합니다.
     * 하위 폴더 이름이 규격과 다르면 파일 이름으로 종류를 추측합니다 (char_*, bg_* → characters, .mp3 → bgm …).
     * @return 복사한 파일 수
     */
    suspend fun importFromTree(treeUri: Uri): Int = withContext(Dispatchers.IO) {
        var copied = 0
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        walk(treeUri, rootId, parentFolder = null) { name, docUri, folder ->
            val target = targetFolder(folder, name) ?: return@walk
            context.contentResolver.openInputStream(docUri)?.use { input ->
                File(target, name).outputStream().use { input.copyTo(it) }
                copied++
            }
        }
        copied
    }

    private fun targetFolder(folder: String?, name: String): File? {
        val lower = name.lowercase()
        val ext = lower.substringAfterLast('.', "")
        return when (folder?.lowercase()) {
            "characters" -> paths.characters
            "bgm" -> paths.bgm
            "sfx" -> paths.sfx
            "voice_samples" -> paths.voiceSamples
            else -> when {
                ext in IMAGE_EXT && (lower.startsWith("char_") || lower.startsWith("bg_")) -> paths.characters
                ext in AUDIO_EXT && lower.startsWith("sample_") -> paths.voiceSamples
                ext == "wav" && lower.substringBeforeLast('.') in REQUIRED_SFX -> paths.sfx
                ext in AUDIO_EXT && lower.startsWith("cyber_") -> paths.bgm
                else -> null
            }
        }
    }

    private fun walk(
        treeUri: Uri,
        docId: String,
        parentFolder: String?,
        depth: Int = 0,
        onFile: (name: String, uri: Uri, folder: String?) -> Unit,
    ) {
        if (depth > 3) return
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        context.contentResolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val name = c.getString(1) ?: continue
                val mime = c.getString(2)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    walk(treeUri, id, name, depth + 1, onFile)
                } else {
                    onFile(name, DocumentsContract.buildDocumentUriUsingTree(treeUri, id), parentFolder)
                }
            }
        }
    }

    private fun findImage(dir: File, stem: String): File? =
        dir.listFiles().orEmpty().firstOrNull { it.nameWithoutExtension.equals(stem, true) && it.extension.lowercase() in IMAGE_EXT }

    private fun findAudio(dir: File, stem: String): File? =
        dir.listFiles().orEmpty().firstOrNull { it.nameWithoutExtension.equals(stem, true) && it.isAudio() }

    private fun File.isAudio() = extension.lowercase() in AUDIO_EXT

    companion object {
        val IMAGE_EXT = setOf("png", "webp", "jpg", "jpeg")
        val AUDIO_EXT = setOf("mp3", "wav", "m4a", "aac", "ogg")
        val REQUIRED_SFX = setOf("glitch_transition", "radio_beep", "bass_drop", "hud_scan", "heartbeat")
    }
}
