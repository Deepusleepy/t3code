package dev.deepu.fast.app.pulls

import dev.deepu.fast.app.settings.DetailSheet

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.projects.SheetButton
import dev.deepu.fast.app.projects.TextEntry
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.pulls.*
import org.json.JSONObject

@Composable
internal fun PullFiltersSheet(search: PullSearch, close: () -> Unit, scopes: @Composable () -> Unit = {}, apply: (PullFilters) -> Unit) {
  var filters by rememberSaveable(stateSaver = listSaver<PullFilters, String>(
    save = { listOf(it.involvement.name, it.drafts.toString(), it.checks?.name.orEmpty(), it.label) },
    restore = { PullFilters(PullInvolvement.valueOf(it[0]), it[1].toBoolean(), it[2].takeIf(String::isNotEmpty)?.let(ChecksState::valueOf), it[3]) },
  )) { mutableStateOf(search.filters) }
  val uri = LocalUriHandler.current
  var failed by remember { mutableStateOf(false) }
  fun github(qualifier: String) {
    val repo = search.repository?.removePrefix("github.com/")
    val scope = if (repo == null) "" else " repo:$repo"
    val state = when (search.status) {
      PullStatus.Open, PullStatus.NeedsReview -> " is:open"
      PullStatus.Merged -> " is:merged"
      PullStatus.Closed -> " is:closed is:unmerged"
      PullStatus.All -> ""
    }
    val query = Uri.encode(buildString {
      append("is:pr $qualifier:@me$scope$state")
      if (search.status == PullStatus.NeedsReview) append(" review-requested:@me")
      if (filters.drafts) append(" draft:true")
      when (filters.checks) {
        ChecksState.Passing -> append(" status:success")
        ChecksState.Failing -> append(" status:failure")
        ChecksState.Pending -> append(" status:pending")
        null -> Unit
      }
      if (filters.label.isNotBlank()) append(" label:").append(JSONObject.quote(filters.label.trim()))
    })
    failed = runCatching { uri.openUri("https://github.com/pulls?q=$query") }.isFailure
  }
  DetailSheet("Filter pull requests", close) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)) {
      scopes()
      Heading("Involvement")
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PullInvolvement.entries.forEach { option ->
          Pill(option.name, option == filters.involvement) { filters = filters.copy(involvement = option) }
        }
      }
      Heading("Checks")
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Pill("Any", filters.checks == null) { filters = filters.copy(checks = null) }
        ChecksState.entries.forEach { option ->
          Pill(option.name, filters.checks == option) { filters = filters.copy(checks = option) }
        }
      }
      Pill("Drafts only", filters.drafts) { filters = filters.copy(drafts = !filters.drafts) }
      TextEntry("Label", filters.label) { filters = filters.copy(label = it.take(200)) }
      SheetButton("Apply filters", { apply(filters.copy(label = filters.label.trim())) })
      SheetButton("Clear filters", { apply(PullFilters()) }, ButtonTone.Secondary)
      if (search.repository?.startsWith("github.com/") != false) {
        Txt("Open in GitHub with your browser account", Fast.type.footnote, Fast.colors.foregroundMuted)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          FastButton("Assigned", ButtonTone.Secondary, { github("assignee") }, Modifier.weight(1f))
          FastButton("Mentioned", ButtonTone.Secondary, { github("mentions") }, Modifier.weight(1f))
        }
        if (failed) Banner("Couldn’t open GitHub.")
      }
    }
  }
}
