package com.venturewatch.companion.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.venturewatch.companion.ui.theme.FocusOutlineWidth
import com.venturewatch.companion.ui.theme.VentureColors

/**
 * Draws a thick, high-contrast outline while the element has keyboard or
 * switch-access focus. Material's default focus state layer is too subtle.
 */
fun Modifier.highVisibilityFocus(cornerRadius: Dp = 12.dp): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    this
        .onFocusChanged { focused = it.isFocused || it.hasFocus }
        .border(
            width = FocusOutlineWidth,
            color = if (focused) VentureColors.Focus else Color.Transparent,
            shape = RoundedCornerShape(cornerRadius)
        )
}
