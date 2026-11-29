package org.anmon.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Typeface
import org.anmon.model.Track
import kotlin.math.absoluteValue

/**
 * Shared procedural artwork and rounded-corner bitmap renderer used by
 * [org.anmon.playback.MediaNotificationManager] and [org.anmon.widget.WidgetUpdater].
 *
 * Consolidates previously duplicated canvas drawing code so notification icons and
 * home-screen widgets render consistent fallback artwork with minimal allocations.
 */
object ProceduralArtworkRenderer {

    private val ACCENT_PALETTE = intArrayOf(
        Color.rgb(139, 92, 246), // Violet
        Color.rgb(99, 102, 241), // Indigo
        Color.rgb(6, 182, 212)   // Cyan
    )

    /**
     * Generates a compact rounded-square monogram bitmap derived deterministically
     * from the track's album and title when no embedded cover art is available.
     *
     * @param track Track metadata used to pick the color seed and monogram letter.
     * @param sizePx Width and height of the output bitmap in pixels.
     * @param cornerRadiusPx Rounded rectangle corner radius in pixels.
     */
    fun createProceduralBitmap(
        track: Track,
        sizePx: Int = 160,
        cornerRadiusPx: Float = 24f
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val seed = (track.album.hashCode() + track.title.hashCode()).absoluteValue
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ACCENT_PALETTE[seed % ACCENT_PALETTE.size]
        }
        canvas.drawRoundRect(
            RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()),
            cornerRadiusPx,
            cornerRadiusPx,
            bgPaint
        )

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = sizePx * 0.40f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        val letter = track.title.take(1).uppercase().ifEmpty { "A" }
        val yPos = canvas.height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(letter, canvas.width / 2f, yPos, textPaint)

        return bitmap
    }

    /**
     * Returns a copy of [bitmap] clipped to rounded corners for home-screen widget RemoteViews.
     */
    fun createRoundedBitmap(bitmap: Bitmap, cornerRadiusPx: Float = 24f): Bitmap {
        val output = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
        }
        val rect = RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(bitmap, 0f, 0f, paint)
        return output
    }
}
