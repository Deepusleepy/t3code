package dev.deepu.fast.app.nav

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.home.checkouts
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.newthread.ProjectPick
import dev.deepu.fast.core.pulls.PullRequestRef
import dev.deepu.fast.core.runtime.T3Core

internal val LocalDestination = staticCompositionLocalOf<LinkDestination?> { null }

internal class LinkDestination(private var uri: Uri? = null) {
  var target by mutableStateOf(DeepLinkParser.parse(uri?.toString()))
    private set

  fun receive(request: LaunchRequest) {
    uri = request.linkUri
    target = request.link
  }

  fun consume() {
    uri = null
    target = null
  }

  companion object {
    val saver = Saver<LinkDestination, Uri>(save = { it.uri }, restore = { LinkDestination(it) })
  }
}

internal fun T3Core.prepareDraft(id: String, chat: DeepLink.NewChat, pull: PullRequestRef? = null, path: String? = null) {
  val draft = newThread(id)
  try {
    val destination = pull?.environment ?: chat.findHost(this)
    if (destination != null) draft.pickHost(destination, remember = false)
    val model = draft.model.value
    val explicit = (pull?.projectId ?: chat.project)?.let { ProjectPick.Existing(it) }
    val project = explicit?.takeIf { pick -> model.projects.any { it.pick == pick } }
      ?: model.projects.singleOrNull { path != null && it.path == path }?.pick
      ?: explicit
      ?: chat.repo?.let { repo -> model.host?.let { checkout(it, repo) } }
    if (project != null) draft.pickProject(project, remember = false)
    if (chat.provider != null || chat.model != null) {
      val provider = draft.model.value.providers.firstOrNull {
        it.usable && (chat.provider == null || it.driver.equals(chat.provider, true) || it.instanceId.equals(chat.provider, true)) &&
          (chat.model == null || it.modelFor(chat.model) != null)
      }
      if (provider != null) {
        val choice = chat.model?.let(provider::modelFor) ?: provider.models.find { it.isDefault } ?: provider.models.firstOrNull()
        if (choice != null) draft.pickModel(ModelPick(provider.instanceId, choice.slug), remember = false)
      }
    }
    draft.edit(chat.prompt)
  } finally {
    draft.close()
  }
}

private fun DeepLink.NewChat.findHost(core: T3Core): EnvironmentId? {
  if (project == null && repo == null) return null
  return core.environments.value.singleOrNull { host ->
    if (project != null) core.shell(host.id)?.value?.state?.projects?.get(project.value) != null
    else repo != null && core.checkout(host.id, repo) != null
  }?.id
}

private fun T3Core.checkout(host: EnvironmentId, repo: String): ProjectPick? {
  val name = repo.removePrefix("https://").trimEnd('/').removeSuffix(".git")
  val match = shell(host)?.value?.state?.checkouts(host, facts.value[host]?.scratchRoot)?.singleOrNull { project ->
    !project.archived && (project.canonicalKey.equals(name, true) || project.repositoryName.equals(name, true) ||
      project.canonicalKey?.endsWith("/$name", true) == true)
  }
  return match?.let { ProjectPick.Existing(it.ref.projectId) }
}
