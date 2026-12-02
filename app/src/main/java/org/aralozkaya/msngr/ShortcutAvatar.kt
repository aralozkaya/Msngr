package org.aralozkaya.msngr

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.toArgb
import org.aralozkaya.msngr.ui.theme.msngrColorScheme

internal const val ADAPTIVE_AVATAR_SIZE = 192

internal data class AdaptiveAvatarPhotoLayout(
    val destLeft: Float,
    val destTop: Float,
    val destRight: Float,
    val destBottom: Float,
    val bleedLeft: Float,
    val bleedTop: Float,
    val bleedRight: Float,
    val bleedBottom: Float,
)

/** Fits [photoWidth]x[photoHeight] inside Android's 2/3 adaptive icon viewport without cropping. */
internal fun adaptiveAvatarPhotoLayout(
    photoWidth: Int,
    photoHeight: Int,
    canvasSize: Int = ADAPTIVE_AVATAR_SIZE,
): AdaptiveAvatarPhotoLayout {
    require(photoWidth > 0 && photoHeight > 0 && canvasSize > 0)
    val viewport = canvasSize * 2f / 3f
    val scale = minOf(viewport / photoWidth, viewport / photoHeight)
    val destWidth = (photoWidth * scale).coerceAtMost(viewport)
    val destHeight = (photoHeight * scale).coerceAtMost(viewport)
    val destLeft = (canvasSize - destWidth) / 2f
    val destTop = (canvasSize - destHeight) / 2f
    val destRight = destLeft + destWidth
    val destBottom = destTop + destHeight
    val fillsWidth = photoWidth >= photoHeight
    val fillsHeight = photoHeight >= photoWidth
    return AdaptiveAvatarPhotoLayout(
        destLeft = destLeft,
        destTop = destTop,
        destRight = destRight,
        destBottom = destBottom,
        bleedLeft = if (fillsWidth) 0f else destLeft,
        bleedTop = if (fillsHeight) 0f else destTop,
        bleedRight = if (fillsWidth) canvasSize.toFloat() else destRight,
        bleedBottom = if (fillsHeight) canvasSize.toFloat() else destBottom,
    )
}

internal fun Context.avatarInitial(name: String): String =
    name.trim().take(1).uppercase(currentAppLocale()).ifBlank { getString(R.string.shortcut_avatar_fallback_initial) }

@Composable
internal fun avatarInitial(name: String): String =
    name.trim().take(1).uppercase(currentAppLocale()).ifBlank {
        androidx.compose.ui.res.stringResource(R.string.shortcut_avatar_fallback_initial)
    }

internal fun Context.shortcutAvatarBitmap(name: String, photo: Bitmap?): Bitmap {
    val size = ADAPTIVE_AVATAR_SIZE
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    val appearance = AppearancePrefs.state(this).value
    val isDark = when (appearance.themeMode) {
        ThemeMode.Dark -> true
        ThemeMode.Light -> false
        ThemeMode.System -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
    }
    val colors = msngrColorScheme(this, appearance, isDark)
    canvas.drawColor(colors.primaryContainer.toArgb())
    if (photo != null && photo.width > 0 && photo.height > 0) {
        val hardwareCopy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && photo.config == Bitmap.Config.HARDWARE) {
            photo.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            null
        }
        val source = hardwareCopy ?: photo
        try {
            val layout = adaptiveAvatarPhotoLayout(source.width, source.height, size)
            val shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val matrix = Matrix().apply {
                setRectToRect(
                    RectF(0f, 0f, source.width.toFloat(), source.height.toFloat()),
                    RectF(layout.destLeft, layout.destTop, layout.destRight, layout.destBottom),
                    Matrix.ScaleToFit.FILL,
                )
            }
            shader.setLocalMatrix(matrix)
            paint.shader = shader
            canvas.drawRect(layout.bleedLeft, layout.bleedTop, layout.bleedRight, layout.bleedBottom, paint)
        } finally {
            hardwareCopy?.recycle()
        }
    } else {
        paint.color = colors.onPrimaryContainer.toArgb()
        paint.typeface = Typeface.DEFAULT
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = size * 22f / 84f
        val initial = avatarInitial(name)
        val metrics = paint.fontMetrics
        canvas.drawText(initial, size / 2f, size / 2f - (metrics.ascent + metrics.descent) / 2f, paint)
    }
    return bitmap
}
