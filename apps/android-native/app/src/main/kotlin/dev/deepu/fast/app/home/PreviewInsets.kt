package dev.deepu.fast.app.home

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp

internal fun Modifier.rootEdges(canvas: Color, header: Dp?, fadeStart: Dp, fadeEnd: Dp) = this

internal fun Modifier.dockEdges(canvas: Color, dock: Dp) = consumeWindowInsets(PaddingValues(bottom = dock))
