package dev.deepu.fast.app.settings

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.access.AccessAdminScreen
import dev.deepu.fast.app.access.GuestShareSheet
import dev.deepu.fast.app.admin.McpServersScreen
import dev.deepu.fast.app.admin.ProvidersAdminScreen
import dev.deepu.fast.app.nav.AdminPage
import dev.deepu.fast.app.projects.ProjectsAdminScreen
import dev.deepu.fast.app.projects.SourceControlScreen
import dev.deepu.fast.app.schedules.WorkflowRunsScreen
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.app.ui.shareText
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.access.accessAdmin
import dev.deepu.fast.core.admin.adminStore
import dev.deepu.fast.core.projects.projectAdmin
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.schedules.workflowRuns
import kotlinx.coroutines.launch

@Composable
internal fun AdminDestination(core: T3Core, page: AdminPage, back: () -> Unit) {
  val scope = rememberCoroutineScope()
  when (page) {
    AdminPage.Access -> AccessDestination(core, back)
    AdminPage.Workflows -> WorkflowRunsScreen(remember(core) { core.workflowRuns(scope) }, back)
    AdminPage.Mcp -> McpServersScreen(remember(core) { core.adminStore(scope) }, onBack = back)
    AdminPage.Providers -> ProvidersAdminScreen(remember(core) { core.adminStore(scope) }, onBack = back)
    AdminPage.Projects -> ProjectsAdminScreen(remember(core) { core.projectAdmin(scope) }, back)
    AdminPage.SourceControl -> SourceControlScreen(remember(core) { core.projectAdmin(scope) }, back)
  }
}

@Composable
internal fun AccessDestination(core: T3Core, back: () -> Unit, thread: ThreadRef? = null, title: String = "") {
  val scope = rememberCoroutineScope()
  val context = LocalContext.current
  val store = remember(core) { core.accessAdmin(scope) }
  val copy: (String) -> Unit = { copyToClipboard(context, it, sensitive = true) }
  val share: (String) -> Unit = { scope.launch { shareText(context, it) } }
  if (thread == null) AccessAdminScreen(store, copy, share, back)
  else GuestShareSheet(store, thread, title, copy, share, back)
}
