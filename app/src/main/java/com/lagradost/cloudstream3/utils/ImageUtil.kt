package com.lagradost.cloudstream3.utils

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import coil3.Image
import coil3.asImage

private val drawableStateCache = LruCache<Long, Drawable.ConstantState>(16)

/// Type safe any image, because THIS IS NOT PYTHON
sealed class UiImage {
    data class Image(
        val url: String,
        val headers: Map<String, String>? = null
    ) : UiImage()

    data class Drawable(@DrawableRes val resId: Int) : UiImage()
    data class Bitmap(val bitmap: android.graphics.Bitmap) : UiImage()
}

fun getCachedDrawable(context: Context, @DrawableRes drawableRes: Int): Drawable? {
    val nightMask = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK).toLong()
    val density = context.resources.displayMetrics.densityDpi.toLong()
    val key = (drawableRes.toLong() shl 32) or ((nightMask and 0xFFFFL) shl 16) or (density and 0xFFFFL)
    drawableStateCache.get(key)?.let { state ->
        return state.newDrawable(context.resources)
    }
    val loaded = ContextCompat.getDrawable(context, drawableRes) ?: return null
    loaded.constantState?.let { state ->
        drawableStateCache.put(key, state)
    }
    return loaded
}

fun getImageFromDrawable(context: Context, drawableRes: Int): Image? {
    return getCachedDrawable(context, drawableRes)?.asImage()
}

fun drawableToBitmap(drawable: Drawable): Bitmap? {
    return when (drawable) {
        is BitmapDrawable -> drawable.bitmap
        else -> {
            val bitmap = createBitmap(drawable.intrinsicWidth, drawable.intrinsicHeight)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            bitmap
        }
    }
}