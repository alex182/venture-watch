package com.venturewatch.companion.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream

/** The part of a picture to keep so it fills the watch's [dstW] x [dstH] (cropped, not squeezed). */
data class Crop(val left: Int, val top: Int, val width: Int, val height: Int)

object CameraPictures {
    /** The largest centred rectangle of [srcW] x [srcH] with the aspect ratio of [dstW] x [dstH]. */
    fun cropToFill(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Crop {
        require(srcW > 0 && srcH > 0 && dstW > 0 && dstH > 0)
        // Compare srcW/srcH with dstW/dstH without rounding.
        return if (srcW.toLong() * dstH > srcH.toLong() * dstW) {
            val w = (srcH.toLong() * dstW / dstH).toInt().coerceAtLeast(1)
            Crop((srcW - w) / 2, 0, w, srcH)
        } else {
            val h = (srcW.toLong() * dstH / dstW).toInt().coerceAtLeast(1)
            Crop(0, (srcH - h) / 2, srcW, h)
        }
    }

    /** Power-of-two downsampling while decoding that still leaves at least the size needed. */
    fun sampleSize(srcW: Int, srcH: Int, needW: Int, needH: Int): Int {
        var s = 1
        while (srcW / (s * 2) >= needW && srcH / (s * 2) >= needH) s *= 2
        return s
    }

    /**
     * Decodes a camera picture (JPEG, PNG...), crops it to fill [w] x [h], and encodes a baseline JPEG
     * the watch can decode, lowering the quality until it is at most [maxBytes]. Null if it can't.
     */
    fun forWatch(picture: ByteArray, w: Int, h: Int, maxBytes: Int): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(picture, 0, picture.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, w, h)
        }
        val src = BitmapFactory.decodeByteArray(picture, 0, picture.size, opts) ?: return null
        val crop = cropToFill(src.width, src.height, w, h)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(
            src,
            Rect(crop.left, crop.top, crop.left + crop.width, crop.top + crop.height),
            Rect(0, 0, w, h),
            Paint(Paint.FILTER_BITMAP_FLAG)
        )
        src.recycle()
        try {
            for (quality in QUALITIES) {
                val bytes = ByteArrayOutputStream().also { out.compress(Bitmap.CompressFormat.JPEG, quality, it) }
                    .toByteArray()
                if (bytes.size <= maxBytes) return bytes
            }
            return null
        } finally {
            out.recycle()
        }
    }

    private val QUALITIES = listOf(75, 60, 45, 30, 20)
}
