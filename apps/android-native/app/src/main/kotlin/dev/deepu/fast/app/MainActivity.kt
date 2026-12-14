package dev.deepu.fast.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.text.BasicText
import dev.deepu.fast.core.CoreBuild

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContent { BasicText(CoreBuild.PROTOCOL_TARGET) }
  }
}
