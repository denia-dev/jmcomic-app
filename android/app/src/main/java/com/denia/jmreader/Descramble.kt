package com.denia.jmreader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect

// Page un-scramble. All layout math lives in DescrambleCore (pure Kotlin,
// covered by the golden-render verification harness — see
// jm-reader/verify-descramble/). This wrapper only handles Bitmap IO.
object Descramble {
    fun splitNum(aid: Int, stem: String): Int = DescrambleCore.splitNum(aid, stem)

    fun decode(bytes: ByteArray, chapterId: String, fileName: String): Bitmap {
        // inScaled = false: the decoder must return the stored pixels 1:1.
        // Density scaling would hand the un-scrambler a resized bitmap whose
        // band math no longer matches the stored layout on some devices.
        val opts = BitmapFactory.Options().apply { inScaled = false }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: throw IllegalStateException("图片解码失败")
        val stem = fileName.substringBeforeLast('.')
        val aid = chapterId.toIntOrNull() ?: return bmp
        val num = DescrambleCore.splitNum(aid, stem)
        val plan = DescrambleCore.bands(bmp.height, num)
        if (plan.isEmpty()) return bmp
        val w = bmp.width
        val h = bmp.height
        var out: Bitmap? = null
        try {
            // Blit bands straight between bitmaps via Canvas instead of
            // allocating two full-image IntArrays on the Java heap (cuts peak
            // memory ~50% on tall/high-res pages during multi-volume downloads).
            out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val paint = Paint().apply {
                isFilterBitmap = false
                isDither = false
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
            }
            val srcRect = Rect()
            val dstRect = Rect()
            for (b in plan) {
                srcRect.set(0, b.srcY, w, b.srcY + b.height)
                dstRect.set(0, b.dstY, w, b.dstY + b.height)
                canvas.drawBitmap(bmp, srcRect, dstRect, paint)
            }
            return out
        } catch (t: Throwable) {
            if (out != null && !out.isRecycled) out.recycle()
            throw t
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }
}
