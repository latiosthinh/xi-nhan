package dev.xperia.aidock.ui

import android.graphics.Typeface
import android.os.Build

/**
 * Shared typography tokens: typeface weights + role letter-spacings (em).
 */
object Type {

    // ponytail: weights are exact on API 28+ only — drop fallbacks at minSdk 28.
    fun w200(): Typeface =
        if (Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.DEFAULT, 200, false)
        else Typeface.DEFAULT

    fun w400(): Typeface =
        if (Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.DEFAULT, 400, false)
        else Typeface.DEFAULT

    fun w500(): Typeface =
        if (Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.DEFAULT, 500, false)
        else Typeface.DEFAULT

    fun w600(): Typeface =
        if (Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.DEFAULT, 600, false)
        else Typeface.DEFAULT_BOLD

    /** Display numerals, big %. */
    const val LS_DISPLAY = -0.04f

    /** Spend figures. */
    const val LS_FIGURE = -0.03f

    /** Titles. */
    const val LS_TITLE = -0.01f

    /** Names. */
    const val LS_NAME = -0.01f

    /** Body. */
    const val LS_BODY = 0f

    /** Captions. */
    const val LS_CAPTION = 0f
}
