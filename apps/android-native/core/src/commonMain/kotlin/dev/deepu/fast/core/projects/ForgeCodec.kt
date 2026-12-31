package dev.deepu.fast.core.projects

import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter

private val providerPattern = Regex("[a-z][a-z0-9-]{0,63}")

data class ForgeKey(val provider: String, val host: String) {
  internal fun payload(): String {
    require(provider.matches(providerPattern) && host.isNotBlank())
    return JsonWriter.encodeStringMap(mapOf("provider" to provider, "host" to host))
  }
}

data class ForgeIntegration(
  val key: ForgeKey,
  val label: String,
  val accounts: List<String>,
  val status: String,
  val canSignIn: Boolean,
  val signedIn: Boolean,
  val hasToken: Boolean,
)

data class DevicePrompt(val key: ForgeKey, val code: String, val verificationUri: String, val expiresAt: Long)

internal fun ForgeKey.prompt(json: String): DevicePrompt {
  val data = json.fields()
  val uri = data.required("verificationUri")
  require(uri.startsWith("https://") && uri.substringAfter("https://").substringBefore('/').isNotBlank())
  return DevicePrompt(this, data.required("userCode"), uri, JsonReader(data.getValue("expiresAt")).readLong())
}

private fun Fields.option(name: String): String? {
  val value = get(name) ?: return null
  if (!JsonReader(value).isObject()) return text(name)
  val option = value.fields()
  return if (option.text("_tag") == "Some") option.required("value") else null
}

private fun Fields.saved(host: String) = get(host)?.let { it != "\"\"" && it != "null" } == true

internal fun Fields.forges(discovery: String): List<ForgeIntegration> {
  val settings = child("sourceControlHosts")
  return discovery.fields().rows("sourceControlProviders").flatMap { item ->
    val kind = item.required("kind")
    val auth = item.child("auth")
    val logins = if ("accounts" in auth) auth.rows("accounts") else emptyList()
    val signIns = settings.child(kind).child("signIns")
    val tokens = settings.child(kind).child("tokens")
    val defaultHost = when (kind) {
      "github" -> "github.com"
      "gitlab" -> "gitlab.com"
      else -> auth.option("host")
    }
    val primary = auth.option("host") ?: defaultHost
    val hosts = buildSet {
      if (item["appSignIn"] == "true") defaultHost?.let(::add)
      primary?.let(::add)
      logins.forEach { add(it.required("host")) }
      addAll(signIns.keys.filter(signIns::saved))
      addAll(tokens.keys.filter(tokens::saved))
      if (isEmpty()) add("")
    }
    hosts.map { host ->
      val accounts = buildSet {
        if (host == primary && auth.text("status") == "authenticated") auth.option("account")?.let(::add)
        logins.filter { it.text("host") == host && it["authenticated"] == "true" }.forEach { add(it.required("account")) }
      }
      val status = when {
        accounts.isNotEmpty() -> accounts.joinToString()
        item.text("status") == "missing" -> item.required("installHint")
        host == primary && auth.option("detail") != null -> auth.option("detail").orEmpty()
        else -> "Signed out"
      }
      ForgeIntegration(
        ForgeKey(kind, host), item.required("label"), accounts.toList(), status,
        item["appSignIn"] == "true" && host == defaultHost, signIns.saved(host), tokens.saved(host),
      )
    }
  }
}

internal fun Fields.disconnectPatch(key: ForgeKey, token: Boolean): String {
  val field = if (token) "tokens" else "signIns"
  val saved = child("sourceControlHosts").child(key.provider).child(field)
  require(saved.saved(key.host))
  val updated = saved + (key.host to "\"\"")
  val provider = mapOf(field to updated.json())
  return settingsPatch(mapOf("sourceControlHosts" to mapOf(key.provider to provider.json()).json()))
}
