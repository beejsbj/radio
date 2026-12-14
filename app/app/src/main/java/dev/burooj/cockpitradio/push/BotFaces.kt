package dev.burooj.cockpitradio.push

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.Bot
import java.io.File

/**
 * Bot faces for notifications. A bot's picture comes from the backend (contract `face_url`) and is
 * kept in the app's cache, so a notification can draw it with Radio closed and no signal. A bot
 * with no picture gets what the bot list shows: its colour with its first letter.
 */
class BotFaces(context: Context) {
    private val dir = File(context.applicationContext.cacheDir, "faces")

    private fun file(botId: String) = File(dir, "${botId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }}.png")

    /** Downloads [bot]'s picture once and keeps it. True when one is now cached. */
    suspend fun fetch(bot: Bot, backend: Backend): Boolean {
        if (bot.faceUrl == null) return false
        val bytes = backend.face(bot.id) ?: return false
        if (BitmapFactory.decodeByteArray(bytes, 0, bytes.size) == null) return false
        dir.mkdirs()
        file(bot.id).writeBytes(bytes)
        return true
    }

    fun hasPicture(botId: String): Boolean = file(botId).isFile

    /** A round [size]-pixel face for [bot]: its cached picture, else its colour and first letter. */
    fun face(botId: String, bot: Bot?, size: Int = 192): Bitmap {
        val picture = file(botId).takeIf { it.isFile }?.let { decode(it, size) }
        return if (picture != null) circle(picture, size) else initial(bot?.name ?: botId, bot?.color, size)
    }

    /** [file] decoded at no more than about twice [size] on its shorter side: an avatar can be any size (PR #55 review). */
    private fun decode(file: File, size: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, size) })
    }

    companion object {
        /** The largest power of two that keeps a [width] by [height] picture's shorter side at least [size]. */
        internal fun sampleSize(width: Int, height: Int, size: Int): Int {
            var sample = 1
            val shorter = minOf(width, height)
            if (shorter <= 0 || size <= 0) return 1
            while (shorter / (sample * 2) >= size) sample *= 2
            return sample
        }
    }

    private fun circle(source: Bitmap, size: Int): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        // Centre-crop the picture to a square.
        val side = minOf(source.width, source.height)
        val from = Rect((source.width - side) / 2, (source.height - side) / 2, (source.width + side) / 2, (source.height + side) / 2)
        canvas.drawBitmap(source, from, RectF(0f, 0f, size.toFloat(), size.toFloat()), paint)
        return out
    }

    private fun initial(name: String, color: String?, size: Int): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = colorOf(color)
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.color = Color.WHITE
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = size * 0.5f
        val baseline = size / 2f - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(name.take(1).uppercase(), size / 2f, baseline, paint)
        return out
    }

    private fun colorOf(css: String?): Int {
        if (css == null) return Color.rgb(0x5B, 0x6B, 0x8C)
        Regex("""hsl\(\s*([\d.]+)\s+([\d.]+)%\s+([\d.]+)%\s*\)""").matchEntire(css.trim())?.let {
            val (h, s, l) = it.destructured
            return Color.HSVToColor(hslToHsv(h.toFloat(), s.toFloat() / 100f, l.toFloat() / 100f))
        }
        return runCatching { Color.parseColor(css.trim()) }.getOrDefault(Color.rgb(0x5B, 0x6B, 0x8C))
    }

    private fun hslToHsv(h: Float, s: Float, l: Float): FloatArray {
        val v = l + s * minOf(l, 1 - l)
        val sv = if (v == 0f) 0f else 2 * (1 - l / v)
        // Darken a little so white initials stay readable on the bright bot colours.
        return floatArrayOf(h, sv, v * 0.8f)
    }
}
