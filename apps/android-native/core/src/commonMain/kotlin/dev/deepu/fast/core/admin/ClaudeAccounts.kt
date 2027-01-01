package dev.deepu.fast.core.admin

import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter.quote

const val CLAUDE_DRIVER = "claudeAgent"

data class ClaudeSettings(
  val defaultInstance: String? = null,
  val defaultModel: String? = null,
  val allowed: Boolean = true,
  private val locked: List<String> = emptyList(),
  private val selection: Map<String, String> = emptyMap(),
) {
  fun locked(path: String) = locked.any { it == path || it.startsWith("$path.") || path.startsWith("$it.") }

  internal fun select(provider: AdminProvider, model: String): String {
    val options = if (model == defaultModel) selection.value("options") else null
    val next = buildMap {
      put("instanceId", quote(provider.id))
      put("model", quote(model))
      if (options != null) put("options", options)
    }
    return obj("patch" to obj("defaultModelSelection" to next.json()))
  }

  internal companion object {
    fun read(settings: Fields, policy: Fields): ClaudeSettings {
      val selection = settings.child("defaultModelSelection")
      val allowed = policy.child("limits").child("providers").value("allowedDrivers")?.elements()
      return ClaudeSettings(
        selection.text("instanceId") ?: selection.text("provider"), selection.text("model"),
        allowed == null || allowed.any { JsonReader(it).readString() == CLAUDE_DRIVER },
        policy.value("lockedSettings")?.elements().orEmpty().map { JsonReader(it).readString() }, selection,
      )
    }
  }
}

internal fun claudeModels(data: Fields) = data.value("models")?.elements().orEmpty()
  .map { it.fields("slug", "isDefault", "isLegacy") }.filterNot { it.flag("isLegacy") }
  .sortedByDescending { it.flag("isDefault") }.map { it.required("slug") }

val AdminRow.claudeAccounts get() = providers.filter { it.driver == CLAUDE_DRIVER }

val AdminProvider.supportsClaudeLogout get() = driver == CLAUDE_DRIVER && auth == "authenticated" && canLogout &&
  (!email.isNullOrBlank() || !profileId.isNullOrBlank())

internal fun AdminProvider.matchesClaudeLogin(confirmed: AdminProvider) =
  supportsClaudeLogout && id == confirmed.id && profileId == confirmed.profileId && email == confirmed.email &&
    workspace == confirmed.workspace && accountLabel == confirmed.accountLabel

fun AdminRow.claudeModel(provider: AdminProvider): String? {
  if (provider.driver != CLAUDE_DRIVER || !provider.enabled || !provider.installed || provider.auth != "authenticated" ||
    !host.canWriteSettings || !claude.allowed || claude.locked("defaultModelSelection")) return null
  return claude.defaultModel?.takeIf { it in provider.models } ?: provider.models.firstOrNull()
}

internal fun AdminRow.switchClaudeDefault(provider: AdminProvider): String? {
  if (provider.id == claude.defaultInstance) return null
  return claudeModel(provider)?.let { claude.select(provider, it) }
}

internal fun AdminRow.createClaudeAccount(name: String, folder: String): String? {
  val label = name.trim()
  val home = folder.trim()
  if (!claude.allowed || claudeAccounts.isEmpty() || label.isEmpty() || home.isEmpty() ||
    label.any { it.isISOControl() } || home.any { it.isISOControl() }) return null
  val slug = label.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(44)
  val base = if (slug.isEmpty()) CLAUDE_DRIVER else "${CLAUDE_DRIVER}_$slug"
  val used = providers.mapTo(mutableSetOf(CLAUDE_DRIVER)) { it.id }
  var id = base
  var suffix = 2
  while (id in used) id = "${base}_${suffix++}"
  if (claude.locked("providerInstances.$id")) return null
  val instance = obj("driver" to quote(CLAUDE_DRIVER), "enabled" to "true",
    "displayName" to quote(label), "config" to obj("homePath" to quote(home)))
  return obj("patch" to "{}", "providerInstanceMutation" to obj(
    "operation" to quote("create"), "instanceId" to quote(id), "instance" to instance))
}
