package dev.deepu.fast.core.usage

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter.quote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

sealed interface UsageAction {
  data class Redeem(val account: UsageAccount, val creditId: String?) : UsageAction
  data class Access(val instanceId: String, val driver: String, val allow: Boolean) : UsageAction
}

internal fun UsageAction.Redeem.payload(): String {
  val credits = requireNotNull(account.limits.resetCredits)
  require(!account.fromReport && !account.limits.restricted && credits.availableCount > 0)
  if (credits.options.isEmpty()) require(creditId == credits.nextCreditId)
  else require(credits.options.any { it.creditId == creditId && it.availableCount > 0 })
  val source = account.sourceId
  val target = if (source == null) """"instanceId":${quote(account.id)}""" else {
    require(creditId != null)
    """"sourceId":${quote(source)},"accountId":${quote(account.id)}"""
  }
  return if (creditId == null) "{$target}" else """{$target,"creditId":${quote(creditId)}}"""
}

private fun String.fields(): Map<String, String> {
  val reader = JsonReader(this)
  reader.beginObject()
  return buildMap {
    while (true) put(reader.nextKeyString() ?: break, reader.readRaw())
    reader.expectEnd()
  }
}

internal fun UsageAction.Access.payload(config: String): String {
  val settings = config.fields().getValue("settings").fields()
  val instances = settings.getValue("providerInstances").fields()
  val instance = instances[instanceId]?.fields().orEmpty().toMutableMap()
  require(instance["driver"] == null || JsonReader(instance.getValue("driver")).readString() == driver)
  instance["driver"] = quote(driver)
  instance["usageAccess"] = quote(if (allow) "allowed" else "denied")
  val fields = instance.entries.joinToString(",") { quote(it.key) + ":" + it.value }
  return """{"patch":{},"providerInstanceMutation":{"operation":"upsert","instanceId":${quote(instanceId)},"instance":{$fields}}}"""
}

internal fun creditResult(reader: JsonReader): String {
  var outcome: String? = null
  var warning: String? = null
  reader.beginObject()
  while (true) {
    when (reader.nextKeyString() ?: break) {
      "outcome" -> outcome = reader.readString()
      "warning" -> warning = reader.readStringOrNull()
      else -> reader.skipValue()
    }
  }
  val message = when (outcome) {
    "reset" -> "Usage reset."
    "nothingToReset" -> "Nothing to reset."
    "alreadyRedeemed" -> "Credit already redeemed."
    "noCredit" -> "No reset credit available."
    else -> reader.fail("Unknown credit outcome")
  }
  return listOfNotNull(message, warning).joinToString(" ")
}

fun T3Core.usageActions(env: EnvironmentId, identity: SessionIdentity): (suspend (UsageAction) -> String)? {
  val registry = runtime as? Registry ?: return null
  val engine = registry.engines.firstOrNull { it.owner.env == env } ?: return null
  val port = registry.port(env) ?: return null
  val session = port.sessions.value ?: return null
  fun valid() = engine.grantLease.isCurrent && engine.permissions.allows("providers:manage") &&
    registry.port(env) === port && port.sessions.value === session && !session.ended.isCompleted &&
    engine.shell.value.confirmedSession === identity
  if (!valid()) return null
  return { action ->
    val context = currentCoroutineContext()
    fun allowed() = context.isActive && valid()
    try {
      val config = session.guardedCall("server.getConfig", "{}", JsonReader::readRaw, ::allowed)
      val current = UsageCodec.accounts(config)
      when (action) {
        is UsageAction.Redeem -> {
          val original = action.account
          require(current.any {
            it.id == original.id && it.sourceId == original.sourceId && it.driver == original.driver &&
              it.workspaceId == original.workspaceId && it.email == original.email &&
              it.limits.credentialFingerprint == original.limits.credentialFingerprint &&
              it.limits.resetCredits == original.limits.resetCredits && !it.limits.restricted
          })
          session.guardedCall("provider.consumeResetCredit", action.payload(), ::creditResult, ::allowed)
        }
        is UsageAction.Access -> {
          require(current.any { it.isNative && it.id == action.instanceId && it.driver == action.driver })
          session.guardedCall("server.updateSettings", action.payload(config), { it.skipValue() }, ::allowed)
          "Usage access updated."
        }
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: Exception) {
      "The host didn’t confirm the change. Check usage before retrying."
    }
  }
}
