package dev.deepu.fast.app.theme

import androidx.compose.ui.Modifier
import dev.deepu.fast.app.design.fastClickable as designClickable

typealias FastMotion = dev.deepu.fast.app.design.FastMotion
typealias FastPress = dev.deepu.fast.app.design.FastPressFeedback
typealias FastGeometry = dev.deepu.fast.app.design.FastGeometry

fun Modifier.fastClickable(target: FastPress, enabled: Boolean = true, onClick: () -> Unit) =
  designClickable(target, enabled, onClick)
