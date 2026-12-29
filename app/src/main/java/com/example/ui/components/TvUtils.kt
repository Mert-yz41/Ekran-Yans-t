package com.example.ui.components

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

object TvUtils {
    fun isRunningOnTv(context: Context): Boolean {
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        return uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }
}

@Composable
fun rememberIsTv(): Boolean {
    val context = LocalContext.current
    return remember(context) { TvUtils.isRunningOnTv(context) }
}

/**
 * Adds a high-visibility D-pad / TV remote focus ring and subtle lift scale
 * without affecting phone/touch tap behavior.
 */
fun Modifier.tvFocusHighlight(
    accentColor: Color,
    shape: Shape = RoundedCornerShape(24.dp),
    idleBorderColor: Color = Color.Transparent,
    idleBorderWidth: Dp = 1.2.dp,
    focusedBorderWidth: Dp = 3.dp,
    focusedScale: Float = 1.035f,
    onFocusedChange: ((Boolean) -> Unit)? = null,
): Modifier = composed {
    var isFocused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (isFocused) focusedScale else 1f,
        animationSpec = spring(stiffness = 500f),
        label = "tv_focus_scale",
    )
    val borderColor by animateColorAsState(
        targetValue = if (isFocused) accentColor else idleBorderColor,
        label = "tv_focus_border",
    )
    val borderWidth = if (isFocused) focusedBorderWidth else idleBorderWidth

    this
        .onFocusChanged { state ->
            val focused = state.isFocused || state.hasFocus
            if (isFocused != focused) {
                isFocused = focused
                onFocusedChange?.invoke(focused)
            }
        }
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .border(width = borderWidth, color = borderColor, shape = shape)
}
