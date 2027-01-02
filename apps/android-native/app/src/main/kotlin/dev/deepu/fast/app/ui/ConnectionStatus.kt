package dev.deepu.fast.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import kotlinx.coroutines.delay

internal val LocalConnectingHosts = compositionLocalOf<Set<EnvironmentId>> { emptySet() }

@Composable
internal fun connectingHosts(hosts: List<EnvironmentModel>): Set<EnvironmentId> {
  val pending = mutableSetOf<EnvironmentId>()
  for (host in hosts) key(host.id) {
    var waiting by remember(host.link) { mutableStateOf(host.link == LinkStatus.Offline) }
    if (waiting) LaunchedEffect(host.id) {
      delay(1_500)
      waiting = false
    }
    if (host.link == LinkStatus.Connecting || waiting) pending.add(host.id)
  }
  return pending
}

@Composable
internal fun EnvironmentModel.displayConnection(): EnvironmentModel =
  if (link == LinkStatus.Offline && id in LocalConnectingHosts.current) copy(link = LinkStatus.Connecting) else this
