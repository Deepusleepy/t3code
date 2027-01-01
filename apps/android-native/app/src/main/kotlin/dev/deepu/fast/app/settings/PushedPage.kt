package dev.deepu.fast.app.settings

import androidx.compose.runtime.saveable.rememberSaveableStateHolder

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.deepu.fast.app.glass.LocalGlassBackdrop
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.PageBackdrop

@Composable
internal fun PushedPage(back: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
  val state = rememberSaveableStateHolder()
  if (!LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)) return
  Dialog(back, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
    CompositionLocalProvider(LocalGlassBackdrop provides null) {
      state.SaveableStateProvider("page") {
        PageBackdrop {
          Column(Modifier.fillMaxSize().background(Fast.colors.screen).imePadding().navigationBarsPadding(),
            content = content)
        }
      }
    }
  }
}

@Composable
internal fun EditorPage(title: String, back: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
  PushedPage(back) {
    SettingsHeader(title, null, back)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
  }
}
