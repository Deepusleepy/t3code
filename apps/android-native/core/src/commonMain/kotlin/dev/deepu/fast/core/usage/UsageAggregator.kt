package dev.deepu.fast.core.usage

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.Timestamp

fun QuotaWindow.resetCountdown(nowMs: Long): String? {
  if (!resetsAt.isPresent) return null
  if (resetsAt.epochMs <= nowMs) return "now"
  val minutes = (resetsAt.epochMs - nowMs) / 60_000
  return when {
    minutes >= 1440 -> "${minutes / 1440}d ${minutes / 60 % 24}h"
    minutes >= 60 -> "${minutes / 60}h ${minutes % 60}m"
    minutes > 0 -> "${minutes}m"
    else -> "<1m"
  }
}

enum class Pace { Under, On, Ahead }

fun QuotaWindow.evenRemaining(nowMs: Long): Double? {
  val minutes = windowDurationMins?.takeIf { it > 0 } ?: return null
  if (!resetsAt.isPresent || resetsAt.epochMs <= nowMs) return null
  return ((resetsAt.epochMs - nowMs) / (minutes * 600.0)).takeIf { it <= 100 }
}

fun QuotaWindow.pace(nowMs: Long): Pace? {
  val delta = remainingPercent - (evenRemaining(nowMs) ?: return null)
  return when {
    delta > 5 -> Pace.Under
    delta < -5 -> Pace.Ahead
    else -> Pace.On
  }
}

object UsageAggregator {
  fun aggregate(hosts: Collection<HostUsage>, range: UsageRange? = null): AggregatedUsage {
    val ordered = hosts.sortedBy { it.environment.value }
    val summaries = ordered.mapNotNull { it.snapshot?.summary }.sortedByDescending { it.readAt }
    val selected = range ?: summaries.firstOrNull()?.range
    val providers = mutableMapOf<String, UsageTotals>()
    val days = mutableMapOf<String, UsageTotals>()
    val models = mutableMapOf<UsageModel, UsageTotals>()
    var total = UsageTotals()
    var sessions = 0L
    val scans = groupScans(summaries.filter { it.range == selected })
    for (scan in scans) {
      val fill = scan.source.accountFill
      val gained = if (fill == null) emptySet() else scan.account?.gainedPeriods().orEmpty()
      fun overlaps(period: String): Boolean {
        val span = fill?.spans?.get(period) ?: return period in gained
        return gained.any { it >= span.first && it <= span.second }
      }
      val lost = if (fill == null || gained.isEmpty()) 0L else fill.sessions.sumOf {
        if (it.periods.any(::overlaps)) it.count else 0L
      }
      sessions += (scan.distinct - lost).coerceAtLeast(0)
      for (bucket in scan.claimed) {
        if (gained.isNotEmpty() && overlaps(bucket.period)) continue
        val model = bucket.model
        total += bucket.totals
        days[bucket.day] = (days[bucket.day] ?: UsageTotals()) + bucket.totals
        models[model] = (models[model] ?: UsageTotals()) + bucket.totals
        providers[model.provider] = (providers[model.provider] ?: UsageTotals()) + bucket.totals
      }
    }
    return AggregatedUsage(ordered, accounts(ordered), selected, total, providers, models, sessions, days)
  }
}

private data class Login(val driver: String, val email: String?, val fingerprint: String?)
private data class LocalAccount(val env: EnvironmentId, val source: String?, val driver: String, val id: String, val fromReport: Boolean)
private data class AccountKey(val login: Login?, val workspace: String?, val local: LocalAccount?)

private class Report(val host: HostUsage, val account: UsageAccount) {
  val login = when {
    account.fromReport -> null
    account.email != null -> Login(account.driver, account.email.trim().lowercase(), null)
    account.limits.credentialFingerprint != null -> Login(account.driver, null, account.limits.credentialFingerprint)
    else -> null
  }
}

private val windowOrder = compareByDescending<QuotaWindow> { it.blocked }
  .thenByDescending { it.usedPercent }
  .thenBy { it.resetsAt.orElse(Timestamp(Long.MAX_VALUE)) }
  .thenBy { it.id }

private fun accounts(hosts: List<HostUsage>): List<AccountUsage> {
  val reports = hosts.flatMap { host -> host.snapshot?.accounts.orEmpty().map { Report(host, it) } }
  val workspaces = mutableMapOf<Login, MutableSet<String>>()
  for (report in reports) {
    val login = report.login ?: continue
    val workspace = report.account.workspaceId ?: continue
    workspaces.getOrPut(login) { mutableSetOf() }.add(workspace)
  }
  val grouped = reports.asSequence().filter { it.account.limits.checkedAt.isPresent }.groupBy { report ->
    val account = report.account
    val known = workspaces[report.login]
    val workspace = account.workspaceId ?: known?.singleOrNull()
    if (report.login == null || (workspace == null && known != null)) {
      val local = LocalAccount(report.host.environment, account.sourceId, account.driver, account.id, account.fromReport)
      AccountKey(report.login, workspace, local)
    } else AccountKey(report.login, workspace, null)
  }
  return grouped.values.map { group ->
    val ranked = group.sortedWith(
      compareByDescending<Report> { !it.account.limits.restricted && it.account.limits.unavailable == null }
        .thenByDescending { it.account.limits.checkedAt }
        .thenByDescending { it.host.status == UsageStatus.Online },
    )
    val winner = ranked.first().account
    val limits = winner.limits
    val credit = ranked.firstOrNull { it.account.limits.resetCredits != null }
    val sorted = limits.copy(
      windows = limits.windows.sortedWith(windowOrder),
      resetCredits = credit?.account?.limits?.resetCredits,
    )
    val account = winner.copy(limits = sorted, plan = ranked.firstNotNullOfOrNull { it.account.plan })
    val source = credit?.takeIf {
      it.host.status == UsageStatus.Online && !it.host.refreshing && !it.account.fromReport && !it.account.limits.restricted
    }?.let { CreditSource(it.host.environment, it.account) }
    AccountUsage(account, group.mapTo(linkedSetOf()) { it.host.environment }, source)
  }.sortedWith(
    compareByDescending<AccountUsage> { it.account.limits.zeroSpendCap || it.account.limits.windows.firstOrNull()?.blocked == true }
      .thenByDescending { it.account.limits.windows.firstOrNull()?.usedPercent }
      .thenBy { it.account.driver }
      .thenBy { it.account.id },
  )
}

private data class Directory(val provider: String, val host: String, val path: String, val volume: String)
private data class Physical(val provider: String, val id: String)
private data class Cell(val model: UsageModel, val day: String, val hour: String?)
private val UsageBucket.period get() = hourStart ?: day
private fun UsageBucket.cell() = Cell(model, day, hourStart)

private class Scan(val source: UsageSource, val readAt: Timestamp, val filtered: Boolean) {
  val buckets = mutableListOf<UsageBucket>()
  var account: Scan? = null
  var distinct = source.distinctSessions
  val supplemental = mutableMapOf<Scan, MutableList<UsageBucket>>()
  val claimed get() = if (supplemental.isEmpty()) buckets else buckets + supplemental.values.flatten()

  private fun records() = buckets.groupingBy { it.period }.fold(0L) { sum, bucket -> sum + bucket.totals.records }

  fun gainedPeriods(): Set<String> = buildSet {
    val owner = root()
    fun compare(other: Scan, added: List<UsageBucket>?) {
      if (other === this@Scan) return
      val theirs = other.source.accountEvents ?: other.records()
      val ours = if (other.source.accountEvents != null) source.accountEvents.orEmpty()
        else if (!filtered && !other.filtered) records() else emptyMap()
      for ((period, count) in theirs) {
        if (count > (ours[period] ?: 0L) && (added == null || added.any { it.period == period })) add(period)
      }
    }
    compare(owner, null)
    owner.supplemental.forEach { (other, added) -> compare(other, added) }
  }

  val quality = when (source.status) {
    "ok" -> 0
    "partial" -> 1
    else -> 2
  }
  var parent = this
  fun root(): Scan {
    var node = this
    while (node.parent !== node) {
      node.parent = node.parent.parent
      node = node.parent
    }
    return node
  }
}

private fun groupScans(summaries: List<UsageSummary>): List<Scan> {
  val directories = mutableMapOf<Directory, Scan>()
  val physical = mutableMapOf<Physical, Scan>()
  val scans = mutableListOf<Scan>()
  for (summary in summaries) {
    val byProvider = summary.sources.map { source ->
      val scan = Scan(source, summary.readAt, summary.filtered)
      val key = Directory(source.provider, source.hostId, source.resolvedHomePath, source.volumeId)
      directories.getOrPut(key) { scan }.root().parent = scan
      source.physicalSourceId?.let { id ->
        physical.getOrPut(Physical(source.provider, id)) { scan }.root().parent = scan
      }
      if (source.status != "missing") scans.add(scan)
      scan
    }.groupBy { it.source.provider }
    for (candidates in byProvider.values) for (scan in candidates) {
      val fill = scan.source.accountFill ?: continue
      scan.account = candidates.find { it.source.resolvedHomePath == fill.account }
    }
    for (bucket in summary.buckets) {
      val candidates = byProvider[bucket.model.provider] ?: continue
      val scan = if (bucket.sourcePath == null) candidates.singleOrNull()
      else candidates.firstOrNull { it.source.resolvedHomePath == bucket.sourcePath }
      scan?.buckets?.add(bucket)
    }
  }
  return scans.groupBy { it.root() }.values.map { group ->
    val best = group.minBy { it.quality }
    best.parent = best
    for (scan in group) scan.parent = best
    if (best.source.status == "ok" && !best.filtered && group.size > 1) {
      val seen = best.buckets.mapTo(mutableSetOf()) { it.cell() }
      for (scan in group) {
        if (scan.source.status != "partial" || scan.readAt <= best.readAt || scan.filtered) continue
        for (bucket in scan.buckets) {
          if (!seen.add(bucket.cell())) continue
          best.supplemental.getOrPut(scan) { mutableListOf() }.add(bucket)
          best.distinct = maxOf(best.distinct, scan.source.distinctSessions)
        }
      }
    }
    best
  }
}
