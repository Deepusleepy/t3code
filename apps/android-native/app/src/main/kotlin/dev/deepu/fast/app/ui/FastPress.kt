package dev.deepu.fast.app.ui

import androidx.compose.foundation.IndicationNodeFactory
import dev.deepu.fast.app.design.FastPressFeedback

data object FastPress : IndicationNodeFactory by FastPressFeedback.Row
