package com.allfiction.app.render

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.allfiction.app.assets.AssetLibrary
import com.allfiction.app.creative.BackgroundPlate
import com.allfiction.app.creative.CameraAngle
import com.allfiction.app.creative.KenBurnsMotion
import com.allfiction.app.creative.SceneContext
import com.allfiction.app.creative.ScriptLine
import com.allfiction.app.creative.SituationTag
import com.allfiction.app.creative.VisualAssetGenerator
import com.allfiction.app.creative.VisualAssetResult
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Phase 0 비주얼: 미리 만든 다각도 실사 캐릭터 시트 + 배경에서 장면에 맞는 컷을 고르고 Ken Burns 모션을 붙입니다.
 * 파일이 없으면 다른 각도 → 배경 → 기본 카드 순서로 대신합니다.
 * (Phase 2 에서는 이 인터페이스 구현을 I2V 엔진으로 바꾸면 됩니다.)
 */
class LocalVisualAssetGenerator(
    private val assets: AssetLibrary,
    private val random: Random = Random.Default,
) : VisualAssetGenerator {

    override suspend fun getSceneAsset(context: SceneContext): VisualAssetResult {
        val preferred = context.preferredAngle?.let { listOf(it) } ?: when (context.slot) {
            ScriptLine.Slot.OPENING -> listOf(CameraAngle.FRONT, CameraAngle.THREE_QUARTER).shuffled(random)
            ScriptLine.Slot.MID_REACTION -> listOf(CameraAngle.FRONT, CameraAngle.SIDE).shuffled(random)
            ScriptLine.Slot.CLOSING -> listOf(CameraAngle.REAR, CameraAngle.SIDE).shuffled(random)
        }
        val order = preferred + (CameraAngle.entries - preferred.toSet())
        for (angle in order) {
            val f = assets.characterImage(angle) ?: continue
            return VisualAssetResult.StillImage(f, angle, motionFor(context.slot, angle), context.durationMs)
        }
        val plate = when (context.situation) {
            SituationTag.TEAMFIGHT, SituationTag.MULTI_KILL -> BackgroundPlate.ARENA
            SituationTag.OBJECTIVE -> BackgroundPlate.CONSOLE
            else -> BackgroundPlate.ALLEY
        }
        (listOf(plate) + BackgroundPlate.entries).forEach { bg ->
            assets.backgroundImage(bg)?.let {
                return VisualAssetResult.StillImage(it, null, KenBurnsMotion(1.0f, 1.15f, -0.05f, 0f, 0.05f, 0f), context.durationMs)
            }
        }
        return VisualAssetResult.GeneratedCard(context.world.characterCodename, context.world.organization, context.durationMs)
    }

    private fun motionFor(slot: ScriptLine.Slot, angle: CameraAngle): KenBurnsMotion = when (slot) {
        // 오프닝: 얼굴 쪽으로 천천히 줌인
        ScriptLine.Slot.OPENING -> KenBurnsMotion(1.0f, 1.18f, 0f, 0.02f, 0f, -0.06f)
        // 리액션: 빠른 펀치 줌 + 글리치
        ScriptLine.Slot.MID_REACTION -> KenBurnsMotion(1.08f, 1.22f, 0.03f, 0f, -0.03f, -0.02f, glitch = true)
        // 마무리: 후면은 멀어지듯 줌아웃, 측면은 옆으로 패닝
        ScriptLine.Slot.CLOSING -> if (angle == CameraAngle.REAR) KenBurnsMotion(1.2f, 1.02f, 0f, -0.04f, 0f, 0.02f)
        else KenBurnsMotion(1.12f, 1.12f, -0.06f, 0f, 0.06f, 0f)
    }
}

/** 렌더에 쓰는 정지 이미지·자막 레이어를 1080×1920 으로 그립니다. */
object FramePainter {
    const val W = 1080
    const val H = 1920

    private val cyan = Color.rgb(0, 229, 255)
    private val magenta = Color.rgb(255, 43, 214)

    /** 아무 크기의 이미지를 9:16 가운데 잘라 1080×1920 PNG 로 */
    fun prepareStill(src: File, out: File): File {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(src.absolutePath, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= W && bounds.outHeight / (sample * 2) >= H) sample *= 2
        val raw = BitmapFactory.decodeFile(src.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: error("이미지를 열 수 없어요: ${src.name}")
        val bmp = applyExifOrientation(src, raw)
        val out9x16 = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(out9x16)
        val scale = max(W.toFloat() / bmp.width, H.toFloat() / bmp.height)
        val sw = (W / scale).toInt()
        val sh = (H / scale).toInt()
        val sx = (bmp.width - sw) / 2
        val sy = (bmp.height - sh) / 2
        c.drawBitmap(bmp, Rect(sx, sy, sx + sw, sy + sh), Rect(0, 0, W, H), Paint(Paint.FILTER_BITMAP_FLAG))
        bmp.recycle()
        save(out9x16, out)
        return out
    }

    /** 휴대폰 사진의 EXIF 회전 정보대로 세워서 돌려줍니다 */
    private fun applyExifOrientation(src: File, bmp: Bitmap): Bitmap {
        val orientation = try {
            android.media.ExifInterface(src.absolutePath)
                .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) { android.media.ExifInterface.ORIENTATION_NORMAL }
        val m = android.graphics.Matrix()
        when (orientation) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            android.media.ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            android.media.ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            else -> return bmp
        }
        val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (rotated !== bmp) bmp.recycle()
        return rotated
    }

    /** 에셋이 없을 때 쓰는 기본 사이버펑크 카드 */
    fun drawCard(title: String, subtitle: String, out: File): File {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bg = Paint().apply {
            shader = LinearGradient(0f, 0f, W.toFloat(), H.toFloat(), Color.rgb(10, 6, 30), Color.rgb(40, 0, 60), Shader.TileMode.CLAMP)
        }
        c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), bg)
        val grid = Paint().apply { color = Color.argb(60, 0, 229, 255); strokeWidth = 2f }
        var y = H * 0.55f
        var step = 18f
        while (y < H) { c.drawLine(0f, y, W.toFloat(), y, grid); y += step; step *= 1.18f }
        for (i in -10..20) c.drawLine(W / 2f, H * 0.55f, W / 2f + i * 140f, H.toFloat(), grid)
        val glow = Paint().apply { shader = RadialGradient(W / 2f, H * 0.42f, 520f, Color.argb(140, 255, 43, 214), Color.TRANSPARENT, Shader.TileMode.CLAMP) }
        c.drawCircle(W / 2f, H * 0.42f, 520f, glow)
        drawCentered(c, title, H * 0.42f, 150f, cyan, bold = true)
        drawCentered(c, subtitle, H * 0.42f + 120f, 56f, Color.WHITE, bold = false)
        save(bmp, out)
        return out
    }

    /** 글리치 전환 프레임: RGB 분리 + 가로 찢김 */
    fun drawGlitch(from: File?, out: File, seed: Int): File {
        val base = from?.let { BitmapFactory.decodeFile(it.absolutePath) }
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.BLACK)
        val rnd = Random(seed)
        if (base != null) {
            val p = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD); alpha = 200 }
            val tintR = Paint(p).apply { colorFilter = android.graphics.PorterDuffColorFilter(Color.RED, PorterDuff.Mode.MULTIPLY) }
            val tintC = Paint(p).apply { colorFilter = android.graphics.PorterDuffColorFilter(Color.CYAN, PorterDuff.Mode.MULTIPLY) }
            c.drawBitmap(base, -18f, 0f, tintR)
            c.drawBitmap(base, 18f, 0f, tintC)
            repeat(14) {
                val top = rnd.nextInt(H)
                val h = 10 + rnd.nextInt(90)
                val dx = rnd.nextInt(-160, 160)
                c.drawBitmap(base, Rect(0, top, W, min(H, top + h)), Rect(dx, top, W + dx, min(H, top + h)), null)
            }
            base.recycle()
        }
        val bar = Paint().apply { color = Color.argb(160, 255, 43, 214) }
        repeat(6) { val t = rnd.nextInt(H).toFloat(); c.drawRect(0f, t, W.toFloat(), t + 6 + rnd.nextInt(20), bar) }
        save(bmp, out)
        return out
    }

    /** 스캔라인 + 비네팅 (모든 컷에 얹는 필름 질감 레이어) */
    fun scanlines(): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val line = Paint().apply { color = Color.argb(26, 0, 0, 0) }
        var y = 0f
        while (y < H) { c.drawRect(0f, y, W.toFloat(), y + 2f, line); y += 5f }
        val vignette = Paint().apply {
            shader = RadialGradient(W / 2f, H / 2f, H * 0.72f, intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Color.argb(150, 0, 0, 0)), floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
        }
        c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), vignette)
        return bmp
    }

    /**
     * 자막·타이틀 레이어. 쇼츠 UI(오른쪽 버튼 열, 아래 제목 영역)를 피해서
     * 타이틀은 위쪽 12~20%, 자막은 화면 58~70% 높이·좌우 8%~82% 안에 둡니다.
     */
    fun captionLayer(title: String?, caption: String?, accent: Boolean = false): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        if (!title.isNullOrBlank()) {
            val box = RectF(W * 0.08f, H * 0.115f, W * 0.82f, H * 0.19f)
            c.drawRoundRect(box, 18f, 18f, Paint().apply { color = Color.argb(170, 5, 5, 16) })
            c.drawRect(box.left, box.top, box.left + 10f, box.bottom, Paint().apply { color = magenta })
            drawWrapped(c, title, box, 64f, cyan, bold = true)
        }
        if (!caption.isNullOrBlank()) {
            val box = RectF(W * 0.08f, H * 0.58f, W * 0.82f, H * 0.70f)
            c.drawRoundRect(box, 22f, 22f, Paint().apply { color = Color.argb(150, 0, 0, 0) })
            drawWrapped(c, caption, box, 58f, if (accent) Color.rgb(255, 230, 80) else Color.WHITE, bold = true)
        }
        return bmp
    }

    private fun drawWrapped(c: Canvas, text: String, box: RectF, size: Float, color: Int, bold: Boolean) {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = size
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setShadowLayer(8f, 0f, 0f, Color.BLACK)
        }
        val width = (box.width() - 48f).toInt()
        var layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER).setMaxLines(2).build()
        while (layout.height > box.height() - 20f && paint.textSize > 30f) {
            paint.textSize -= 4f
            layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setMaxLines(2).build()
        }
        c.save()
        c.translate(box.left + 24f, box.centerY() - layout.height / 2f)
        layout.draw(c)
        c.restore()
    }

    private fun drawCentered(c: Canvas, text: String, y: Float, size: Float, color: Int, bold: Boolean) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color; textSize = size; textAlign = Paint.Align.CENTER
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setShadowLayer(24f, 0f, 0f, color)
        }
        c.drawText(text, W / 2f, y, p)
    }

    fun save(bmp: Bitmap, out: File) {
        out.parentFile?.mkdirs()
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }
}
