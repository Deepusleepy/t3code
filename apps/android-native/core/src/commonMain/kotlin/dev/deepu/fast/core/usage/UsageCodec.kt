package dev.deepu.fast.core.usage

import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.StringPool
import dev.deepu.fast.core.wire.WireFault
import dev.deepu.fast.core.wire.readMembers

object UsageCodec {
  fun limits(text: String): ProviderLimits = decode(text) { limits() }

  fun accounts(text: String): List<UsageAccount> = quotas(text).accounts

  fun quotas(text: String): UsageSnapshot = decode(text) {
    val metadata = mutableListOf<UsageLimitSource>()
    var providers: List<UsageAccount>? = null
    var sources = emptyList<UsageAccount>()
    fields {
      when (it) {
        "providers" -> providers = rows { account(unprobed) }
        "accounts" -> providers = rows { account(fromReport = true) }
        "usageLimitSources" -> if (!readNull()) sources = rows { sourceAccounts(metadata) }.flatten()
        else -> skipValue()
      }
    }
    UsageSnapshot((providers ?: fail("missing providers")) + sources, sources = metadata)
  }

  fun summary(text: String, previous: UsageSummary? = null): UsageSummary = decode(text) {
    var version = 0
    var readAt = Timestamp.None
    var since = ""
    var until = ""
    var zone = ""
    var revision: String? = null
    var notModified = false
    var filtered = false
    var buckets: List<UsageBucket>? = null
    var sources: List<UsageSource>? = null
    var requests = emptyList<UsageAccessRequest>()
    val pool = StringPool()
    fields {
      when (it) {
        "contractVersion" -> version = readInt()
        "readAt" -> readAt = readTimestamp()
        "sinceDay" -> since = day(pool)
        "untilDay" -> until = day(pool)
        "timeZone" -> zone = name()
        "buckets" -> buckets = rows { bucket(pool) }
        "sources" -> sources = rows { source() }
        "revision" -> if (!readNull()) revision = name()
        "notModified" -> if (!readNull()) notModified = readBoolean()
        "modelFilter" -> if (!readNull()) {
          filtered = true
          skipValue()
        }
        "accessRequests" -> if (!readNull()) requests = rows { accessRequest() }
        else -> skipValue()
      }
    }
    if (version !in 4..6 || !readAt.isPresent || since.isEmpty() || until < since || zone.isEmpty()) {
      fail("invalid usage summary")
    }
    val range = UsageRange(since, until, zone)
    val cells = buckets ?: fail("missing buckets")
    val resolved = if (notModified) {
      if (previous == null || previous.range != range || previous.filtered != filtered || revision == null ||
        previous.revision != revision || cells.isNotEmpty()
      ) fail("unmatched usage revision")
      previous.buckets
    } else cells
    UsageSummary(version, readAt, range, resolved, sources ?: fail("missing sources"), requests, revision, filtered)
  }
}

private inline fun <T> decode(text: String, read: JsonReader.() -> T): T =
  with(JsonReader(text)) { read().also { expectEnd() } }

private inline fun JsonReader.fields(read: (String) -> Unit) {
  beginObject()
  while (true) read(nextKeyString() ?: break)
}

private inline fun <T : Any> JsonReader.rows(read: () -> T?): List<T> = buildList {
  beginArray()
  while (nextElement()) {
    val start = pos
    try {
      read()?.let { add(it) }
    } catch (_: WireFault) {
      pos = start
      skipValue()
    }
  }
}

private fun JsonReader.name() = readString().trim().ifEmpty { fail("blank usage field") }
private fun JsonReader.names() = rows { name() }

private fun JsonReader.day(pool: StringPool): String {
  val day = readPooled(pool).trim()
  if (day.length != 10) fail("invalid usage day")
  for (i in day.indices) {
    val valid = if (i == 4 || i == 7) day[i] == '-' else day[i] in '0'..'9'
    if (!valid) fail("invalid usage day")
  }
  return day
}

private fun JsonReader.number(): Double {
  if (!isNumber()) fail("expected number")
  return readRaw().toDoubleOrNull()?.takeIf { it.isFinite() } ?: fail("invalid usage number")
}

private fun JsonReader.window(): QuotaWindow {
  var id = ""
  var kind = ""
  var label = ""
  var used = Double.NaN
  var reset = Timestamp.None
  var duration: Long? = null
  var overage = false
  var models = emptyList<String>()
  var providers = emptyList<String>()
  fields {
    when (it) {
      "id" -> id = name()
      "kind" -> kind = name()
      "label" -> label = name()
      "usedPercent" -> used = number()
      "resetsAt" -> reset = readTimestamp()
      "windowDurationMins" -> if (!readNull()) duration = readCount()
      "overageAllowed" -> if (!readNull()) overage = readBoolean()
      "modelIds" -> if (!readNull()) models = names()
      "providerIds" -> if (!readNull()) providers = names()
      else -> skipValue()
    }
  }
  if (id.isEmpty() || label.isEmpty() || used !in 0.0..100.0) fail("invalid usage window")
  when (kind) {
    "session", "weekly", "monthly", "other" -> return QuotaWindow(id, kind, label, used, reset, duration, overage, models, providers)
    else -> fail("unknown window kind")
  }
}

private fun JsonReader.creditOption(): ResetCreditOption {
  var id = ""
  var label = ""
  var description = ""
  var count = -1L
  var expires = Timestamp.None
  fields {
    when (it) {
      "creditId" -> id = name()
      "label" -> label = name()
      "description" -> description = name()
      "availableCount" -> count = readCount()
      "expiresAt" -> expires = readTimestamp()
      else -> skipValue()
    }
  }
  if (id.isEmpty() || label.isEmpty() || description.isEmpty() || count < 0) fail("invalid reset credit")
  return ResetCreditOption(id, label, description, count, expires)
}

private fun JsonReader.credits(): ResetCredits {
  var count = -1L
  var expires = Timestamp.None
  var id: String? = null
  var options = emptyList<ResetCreditOption>()
  fields {
    when (it) {
      "availableCount" -> count = readCount()
      "nextExpiresAt" -> expires = readTimestamp()
      "nextCreditId" -> if (!readNull()) id = name()
      "options" -> if (!readNull()) options = rows { creditOption() }
      else -> skipValue()
    }
  }
  if (count < 0) fail("missing reset credit count")
  return ResetCredits(count, expires, id, options)
}

private fun JsonReader.limits(): ProviderLimits {
  var checked = Timestamp.None
  var windows: List<QuotaWindow>? = null
  var credits: ResetCredits? = null
  var cap = false
  var needsAccess = false
  var denied = false
  var reason: String? = null
  var message: String? = null
  var fingerprint: String? = null
  fields {
    when (it) {
      "checkedAt" -> checked = readTimestamp()
      "windows" -> windows = rows { window() }
      "zeroSpendCap" -> if (!readNull()) cap = readBoolean()
      "resetCredits" -> if (!readNull()) credits = credits()
      "credentialFingerprint" -> if (!readNull()) fingerprint = name()
      "needsUsageAccess" -> if (!readNull()) needsAccess = readBoolean()
      "usageAccessDenied" -> if (!readNull()) denied = readBoolean()
      "unavailable" -> if (!readNull()) fields { field ->
        when (field) {
          "reason" -> reason = name()
          "message" -> message = readStringOrNull()
          else -> skipValue()
        }
      }
      else -> skipValue()
    }
  }
  if (!checked.isPresent) fail("invalid quota timestamp")
  if (denied || needsAccess || reason == "unsupported") {
    return ProviderLimits(checked, emptyList(), needsUsageAccess = needsAccess, usageAccessDenied = denied, unavailable = reason, message = message)
  }
  return ProviderLimits(checked, windows ?: fail("missing windows"), credits, cap, unavailable = reason, credentialFingerprint = fingerprint, message = message)
}

private val unprobed = ProviderLimits(Timestamp.None, emptyList())

private fun JsonReader.account(defaultLimits: ProviderLimits? = null, fromReport: Boolean = false): UsageAccount? {
  var id = ""
  var driver = ""
  var enabled = true
  var display: String? = null
  var email: String? = null
  var workspace: String? = null
  var plan: String? = null
  var limits = defaultLimits
  var instance: String? = null
  var sourceLabel: String? = null
  var models = emptyList<String>()
  fields {
    when (it) {
      "id" -> id = name()
      "instanceId" -> if (!readNull()) {
        val value = name()
        if (fromReport) instance = value else id = value
      }
      "sourceLabel" -> sourceLabel = readStringOrNull()
      "models" -> if (defaultLimits != null) skipValue() else if (!readNull()) models = names()
      "driver" -> driver = name()
      "enabled" -> enabled = readBoolean()
      "displayName", "label" -> display = readStringOrNull()
      "email" -> if (!readNull()) email = name()
      "workspaceId" -> if (!readNull()) workspace = name()
      "plan" -> if (!readNull()) plan = name()
      "auth" -> if (!readNull()) fields { field ->
        when (field) {
          "email" -> if (!readNull()) email = name()
          "workspaceId" -> if (!readNull()) workspace = name()
          "label" -> if (!readNull()) plan = name()
          else -> skipValue()
        }
      }
      "usageLimits", "limits" -> if (!readNull()) limits = limits()
      else -> skipValue()
    }
  }
  if (!enabled || id.isEmpty() || driver.isEmpty()) return null
  return UsageAccount(id, driver, limits ?: return null, display, email, workspace, plan, fromReport = fromReport, providerInstanceId = instance, sourceLabel = sourceLabel, models = models)
}

private fun JsonReader.sourceAccounts(metadata: MutableList<UsageLimitSource>): List<UsageAccount> {
  var sourceLabel: String? = null
  var error: String? = null
  var unread = emptyList<String>()
  var id = ""
  var checked = Timestamp.None
  var accounts = emptyList<UsageAccount>()
  var quotas = emptyList<UsageAccount>()
  fields {
    when (it) {
      "id" -> id = name()
      "checkedAt" -> checked = readTimestamp()
      "label" -> sourceLabel = readStringOrNull()
      "error" -> error = readStringOrNull()
      "unreadProviders" -> if (!readNull()) unread = names()
      "accounts" -> accounts = rows { account() }
      "quotaAccounts" -> if (!readNull()) quotas = rows {
        var key = ""
        var instance: String? = null
        var label = ""
        var windows = emptyList<QuotaWindow>()
        fields { field ->
          when (field) {
            "id" -> key = name()
            "providerInstanceId" -> if (!readNull()) instance = name()
            "label" -> label = name()
            "windows" -> windows = rows { window() }
            else -> skipValue()
          }
        }
        if (key.isEmpty() || label.isEmpty()) fail("invalid quota account")
        UsageAccount(key, "http", ProviderLimits(Timestamp.None, windows), label, providerInstanceId = instance)
      }
      else -> skipValue()
    }
  }
  if (id.isEmpty() || !checked.isPresent) fail("invalid quota source")
  metadata += UsageLimitSource(id, sourceLabel, error, unread)
  return accounts.map { it.copy(sourceId = id, sourceLabel = sourceLabel) } +
    quotas.map { it.copy(sourceId = id, sourceLabel = sourceLabel, limits = it.limits.copy(checkedAt = checked)) }
}

private object Tokens : KeyTable("usage tokens") {
  val input = required("uncachedInputTokens")
  val cached = required("cachedInputTokens")
  val creation = required("cacheCreationTokens")
  val output = required("outputTokens")
  val reasoning = required("reasoningTokens")
}

private fun JsonReader.tokens(): TokenTotals {
  var input = 0L
  var cached = 0L
  var creation = 0L
  var output = 0L
  var reasoning = 0L
  readMembers(Tokens) {
    when (it) {
      Tokens.input -> input = readCount()
      Tokens.cached -> cached = readCount()
      Tokens.creation -> creation = readCount()
      Tokens.output -> output = readCount()
      Tokens.reasoning -> reasoning = readCount()
    }
  }
  return TokenTotals(input, cached, creation, output, reasoning)
}

private object Bucket : KeyTable("usage bucket") {
  val day = required("day")
  val hour = key("hourStart")
  val provider = required("provider")
  val model = required("model")
  val path = key("sourcePath")
  val tokens = required("totals")
  val cost = required("costUsd")
  val t3 = key("t3CostUsd")
  val savings = required("cacheSavingsUsd")
  val priced = key("pricedCachedInputTokens")
  val source = required("costSource")
  val records = required("records")
  val unpriced = required("unpricedRecords")
  val unpricedTokens = key("unpricedTokens")
  val sessions = required("sessions")
}

private fun JsonReader.bucket(pool: StringPool): UsageBucket {
  var day = ""
  var hour: String? = null
  var provider = ""
  var model = ""
  var path: String? = null
  var tokens = TokenTotals()
  var cost = 0.0
  var t3 = 0.0
  var savings = 0.0
  var priced: Long? = null
  var source = ""
  var records = 0L
  var unpriced = 0L
  var unpricedTokens: Long? = null
  var sessions = 0L
  readMembers(Bucket) {
    when (it) {
      Bucket.day -> day = day(pool)
      Bucket.hour -> if (!readNull()) hour = name()
      Bucket.provider -> provider = readPooled(pool)
      Bucket.model -> model = readPooled(pool)
      Bucket.path -> if (!readNull()) path = readPooled(pool)
      Bucket.tokens -> tokens = tokens()
      Bucket.cost -> cost = number()
      Bucket.t3 -> if (!readNull()) t3 = number()
      Bucket.savings -> savings = number()
      Bucket.priced -> if (!readNull()) priced = readCount()
      Bucket.source -> source = readPooled(pool)
      Bucket.records -> records = readCount()
      Bucket.unpriced -> unpriced = readCount()
      Bucket.unpricedTokens -> if (!readNull()) unpricedTokens = readCount()
      Bucket.sessions -> sessions = readCount()
    }
  }
  if (provider.isBlank() || model.isBlank()) fail("invalid usage model")
  when (source) {
    "providerReported", "modelPriced", "unpriced" -> Unit
    else -> fail("unknown usage cost source")
  }
  val totals = UsageTotals(tokens, cost, t3, savings, priced, records, unpriced)
  return UsageBucket(day, hour, UsageModel(provider, model), path, totals, source, sessions, unpricedTokens)
}

private fun JsonReader.accountFill(): AccountFill {
  var account = ""
  val spans = mutableMapOf<String, Pair<String, String>>()
  var sessions = emptyList<FillSessions>()
  fields {
    when (it) {
      "account" -> account = name()
      "spans" -> fields { period ->
        val span = names()
        if (span.size == 2) spans[period] = span[0] to span[1]
      }
      "sessions" -> sessions = rows {
        var count = 0L
        var periods = emptyList<String>()
        fields { field ->
          when (field) {
            "count" -> count = readCount()
            "periods" -> periods = names()
            else -> skipValue()
          }
        }
        FillSessions(count, periods)
      }
      else -> skipValue()
    }
  }
  return AccountFill(account, spans, sessions)
}

private fun JsonReader.source(): UsageSource {
  var events: Map<String, Long>? = null
  var fill: AccountFill? = null
  var host = ""
  var provider = ""
  var path = ""
  var volume: String? = null
  var physical: String? = null
  var status = ""
  var sessions = 0L
  var refreshing = false
  var message: String? = null
  fields {
    when (it) {
      "fingerprint" -> fields { field ->
        when (field) {
          "hostId" -> host = name()
          "provider" -> provider = name()
          "resolvedHomePath" -> path = readString()
          "volumeId" -> volume = readString()
          "physicalSourceId" -> if (!readNull()) physical = name()
          else -> skipValue()
        }
      }
      "status" -> status = name()
      "distinctSessions" -> sessions = readCount()
      "accountEvents" -> if (!readNull()) events = buildMap { fields { period -> put(period, readCount()) } }
      "accountFill" -> if (!readNull()) fill = accountFill()
      "message" -> message = readStringOrNull()
      "refreshing" -> if (!readNull()) refreshing = readBoolean()
      else -> skipValue()
    }
  }
  if (host.isEmpty() || provider.isEmpty() || path.isBlank()) fail("invalid source fingerprint")
  when (status) {
    "ok", "missing", "partial", "failed" -> Unit
    else -> fail("unknown usage source")
  }
  return UsageSource(provider, host, path, volume ?: fail("missing volume"), physical, status, sessions, refreshing, message, events, fill)
}

private fun JsonReader.accessRequest(): UsageAccessRequest {
  var instance = ""
  var driver = ""
  var provider = ""
  fields {
    when (it) {
      "instanceId" -> instance = name()
      "driver" -> driver = name()
      "provider" -> provider = name()
      else -> skipValue()
    }
  }
  if (instance.isEmpty() || driver.isEmpty() || provider.isEmpty()) fail("invalid usage access request")
  return UsageAccessRequest(instance, driver, provider)
}
