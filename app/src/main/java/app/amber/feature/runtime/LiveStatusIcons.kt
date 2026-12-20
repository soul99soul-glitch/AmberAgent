package app.amber.feature.runtime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.util.LruCache
import androidx.core.graphics.drawable.IconCompat
import androidx.core.graphics.drawable.toBitmap
import app.amber.agent.R
import app.amber.feature.bot.SpecialistBotStore

/** The avatar store publishes a new, bounded preview byte array when the portrait changes. */
internal class LiveStatusIcons(private val context: Context) {
    private val circles = LruCache<Pair<Any?, Int>, Bitmap>(12)
    private val trackers = LruCache<Int, IconCompat>(3)

    fun tracker(color: Int): IconCompat = trackers[color] ?: run {
        val disc = requireNotNull(context.getDrawable(R.drawable.amberagent_live_tracker)).mutate()
        disc.setTint(color)
        IconCompat.createWithBitmap(disc.toBitmap()).also { trackers.put(color, it) }
    }

    fun quietCircle(color: Int, portrait: ByteArray? = null, botEmoji: String? = null): Bitmap {
        // A bot must never inherit the main persona's face. ByteArray keys compare by identity.
        val emoji = botEmoji?.takeUnless { it == SpecialistBotStore.DEFAULT_AVATAR_EMOJI || it.isBlank() }
        val bytes = portrait.takeIf { botEmoji == null }
        val key = (emoji ?: bytes) to color
        circles[key]?.let { return it }
        val source = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        val result = Bitmap.createBitmap(PX, PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val c = PX / 2f
        val r = PX * 0.44f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (source != null) {
            val scale = 2 * r / minOf(source.width, source.height)
            paint.shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(Matrix().apply {
                    setScale(scale, scale)
                    postTranslate(c - source.width * scale / 2, c - source.height * scale / 2)
                })
            }
            canvas.drawCircle(c, c, r, paint)
            paint.shader = null
        } else {
            paint.color = 0xFF1E1915.toInt()
            canvas.drawCircle(c, c, r, paint)
            if (emoji == null) {
                context.getDrawable(R.drawable.amberagent_live_status_icon)?.apply {
                    setBounds(30, 30, 114, 114)
                    draw(canvas)
                }
            } else {
                paint.textAlign = Paint.Align.CENTER
                paint.color = android.graphics.Color.WHITE
                paint.textSize = 72f
                paint.textSize *= minOf(1f, 96f / paint.measureText(emoji))
                canvas.drawText(emoji, c, c - (paint.ascent() + paint.descent()) / 2, paint)
            }
        }
        val d = c + r * 0.707f
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        canvas.drawCircle(d, d, PX * 0.13f, paint)
        paint.xfermode = null
        paint.color = color
        canvas.drawCircle(d, d, PX * 0.092f, paint)
        circles.put(key, result)
        return result
    }

    private companion object {
        const val PX = 144
    }
}
