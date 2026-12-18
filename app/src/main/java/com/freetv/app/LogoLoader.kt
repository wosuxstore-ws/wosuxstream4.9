package com.freetv.app

import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.widget.ImageView
import coil.load
import kotlin.math.min

/**
 * Premium logo loading: logos are shown sharp and never blown up.
 *
 * Coil already decodes a big logo down to the view size (crisp). The blur comes from SMALL logos that the ImageView
 * stretches 4-6x with fitCenter. So: normal fit when the stretch is moderate, and a cap of MAX_UPSCALE when it is not
 * (the logo then simply sits a bit smaller, centered, on its plate instead of turning into a soft smear).
 */
private const val MAX_UPSCALE = 2.5f

fun ImageView.loadLogo(
    data: Any?,
    placeholderRes: Int = 0,
    errorRes: Int = 0,
    onError: (() -> Unit)? = null,
    onSuccess: (() -> Unit)? = null
) {
    scaleType = ImageView.ScaleType.FIT_CENTER // a recycled view may still hold the capped MATRIX scale of its previous logo
    val view = this
    load(data) {
        crossfade(false) // no cross-fade: the drawable must be the bitmap itself so its real size can be measured
        if (placeholderRes != 0) placeholder(placeholderRes)
        if (errorRes != 0) error(errorRes)
        listener(
            onError = { _, _ -> onError?.invoke() },
            onSuccess = { _, result ->
                view.capUpscale(result.drawable)
                onSuccess?.invoke()
            }
        )
    }
}

private fun ImageView.capUpscale(d: Drawable) {
    val dw = d.intrinsicWidth
    val dh = d.intrinsicHeight
    if (dw <= 0 || dh <= 0) return
    // Size of the view (a view that is still GONE has no size yet: use its fixed layout size, else leave fitCenter)
    val w = if (width > 0) width else (layoutParams?.width ?: 0)
    val h = if (height > 0) height else (layoutParams?.height ?: 0)
    val aw = (w - paddingLeft - paddingRight).toFloat()
    val ah = (h - paddingTop - paddingBottom).toFloat()
    if (aw <= 0f || ah <= 0f) return
    val fit = min(aw / dw, ah / dh)
    if (fit <= MAX_UPSCALE) return // fitCenter is fine (also the case for every large logo)
    val m = Matrix()
    m.setScale(MAX_UPSCALE, MAX_UPSCALE)
    m.postTranslate((aw - dw * MAX_UPSCALE) / 2f, (ah - dh * MAX_UPSCALE) / 2f) // ImageView adds the padding itself
    scaleType = ImageView.ScaleType.MATRIX
    imageMatrix = m
}
