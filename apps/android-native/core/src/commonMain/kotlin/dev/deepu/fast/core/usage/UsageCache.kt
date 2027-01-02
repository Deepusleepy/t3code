package dev.deepu.fast.core.usage

import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.engine.EnvironmentEngine
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.persist.BlobCodec
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.BlobReader
import dev.deepu.fast.core.persist.BlobWriter
import dev.deepu.fast.core.persist.SnapshotKind

internal suspend fun EnvironmentEngine.cachedUsage(range: UsageRange): UsageSnapshot? {
  val data = cache.snapshot(owner, SnapshotKind.Usage) ?: return null
  if (!grantLease.isCurrent || !permissions.allows("orchestration:read")) return null
  return try {
    val value = UsageCache.decode(data)
    if (value.summary == null || value.summary.range == range) value else value.copy(summary = null)
  } catch (_: BlobFormatException) {
    null
  }
}

internal object UsageCache : BlobCodec<UsageSnapshot> {
  private const val FORMAT = 2

  override fun encode(value: UsageSnapshot) = with(BlobWriter(FORMAT)) {
    list(value.accounts) { account ->
      string(account.id)
      string(account.driver)
      with(account.limits) {
        long(checkedAt.epochMs)
        list(windows) { window ->
          string(window.id)
          string(window.kind)
          string(window.label)
          long(window.usedPercent.toBits())
          long(window.resetsAt.epochMs)
          nullable(window.windowDurationMins, BlobWriter::long)
          bool(window.overageAllowed)
          list(window.modelIds, BlobWriter::string)
          list(window.providerIds, BlobWriter::string)
        }
        nullable(resetCredits) { credits ->
          long(credits.availableCount)
          long(credits.nextExpiresAt.epochMs)
          text(credits.nextCreditId)
          list(credits.options) {
            string(it.creditId)
            string(it.label)
            string(it.description)
            long(it.availableCount)
            long(it.expiresAt.epochMs)
          }
        }
        bool(zeroSpendCap)
        bool(needsUsageAccess)
        bool(usageAccessDenied)
        text(unavailable)
        text(credentialFingerprint)
        text(message)
      }
      text(account.displayName)
      text(account.email)
      text(account.workspaceId)
      text(account.plan)
      text(account.sourceId)
      bool(account.fromReport)
      text(account.providerInstanceId)
      text(account.sourceLabel)
      list(account.models, BlobWriter::string)
    }
    list(value.sources) {
      string(it.id)
      text(it.label)
      text(it.error)
      list(it.unreadProviders, BlobWriter::string)
    }
    bool(value.historyFailed)
    nullable(value.summary) { summary ->
      int(summary.contractVersion)
      long(summary.readAt.epochMs)
      string(summary.range.sinceDay)
      string(summary.range.untilDay)
      string(summary.range.timeZone)
      list(summary.buckets) { bucket ->
        string(bucket.day)
        text(bucket.hourStart)
        string(bucket.model.provider)
        string(bucket.model.model)
        text(bucket.sourcePath)
        with(bucket.totals) {
          long(tokens.uncachedInputTokens)
          long(tokens.cachedInputTokens)
          long(tokens.cacheCreationTokens)
          long(tokens.outputTokens)
          long(tokens.reasoningTokens)
          long(costUsd.toBits())
          long(t3CostUsd.toBits())
          long(cacheSavingsUsd.toBits())
          nullable(pricedCachedInputTokens, BlobWriter::long)
          long(records)
          long(unpricedRecords)
        }
        string(bucket.costSource)
        long(bucket.sessions)
        nullable(bucket.unpricedTokens, BlobWriter::long)
      }
      list(summary.sources) {
        string(it.provider)
        string(it.hostId)
        string(it.resolvedHomePath)
        string(it.volumeId)
        text(it.physicalSourceId)
        string(it.status)
        long(it.distinctSessions)
        bool(it.refreshing)
        text(it.message)
        nullable(it.accountEvents) { events ->
          list(events.entries.toList()) { (period, count) ->
            string(period)
            long(count)
          }
        }
        nullable(it.accountFill) { fill ->
          string(fill.account)
          list(fill.spans.entries.toList()) { (period, span) ->
            string(period)
            string(span.first)
            string(span.second)
          }
          list(fill.sessions) { session ->
            long(session.count)
            list(session.periods, BlobWriter::string)
          }
        }
      }
      list(summary.accessRequests) {
        string(it.instanceId)
        string(it.driver)
        string(it.provider)
      }
      text(summary.revision)
      bool(summary.filtered)
    }
    toBlob()
  }

  private fun BlobWriter.text(value: String?) = nullable(value, BlobWriter::string)
  private fun BlobReader.text() = nullable(BlobReader::string)
  private fun BlobReader.time() = Timestamp(long())
  private fun BlobReader.number() = Double.fromBits(long())

  override fun decode(blob: Blob) = with(BlobReader(blob, FORMAT, previous = 1)) {
    val accounts = list {
      val id = string()
      val driver = string()
      val checked = time()
      val windows = list {
        QuotaWindow(string(), string(), string(), number(), time(), nullable(BlobReader::long), bool(), list(BlobReader::string), list(BlobReader::string))
      }
      val credits = nullable {
        ResetCredits(long(), time(), text(), list { ResetCreditOption(string(), string(), string(), long(), time()) })
      }
      val limits = ProviderLimits(checked, windows, credits, bool(), bool(), bool(), text(), text(), text())
      UsageAccount(id, driver, limits, text(), text(), text(), text(), text(), bool(), text(), text(), list(BlobReader::string))
    }
    val sources = list { UsageLimitSource(string(), text(), text(), list(BlobReader::string)) }
    val failed = bool()
    val summary = nullable {
      val contract = int()
      val readAt = time()
      val range = UsageRange(string(), string(), string())
      val buckets = list {
        val day = string()
        val hour = text()
        val model = UsageModel(string(), string())
        val path = text()
        val tokens = TokenTotals(long(), long(), long(), long(), long())
        val totals = UsageTotals(tokens, number(), number(), number(), nullable(BlobReader::long), long(), long())
        UsageBucket(day, hour, model, path, totals, string(), long(), nullable(BlobReader::long))
      }
      val scans = list {
        UsageSource(string(), string(), string(), string(), text(), string(), long(), bool(), text(),
          if (version < 2) null else nullable { list { string() to long() }.toMap() },
          if (version < 2) null else nullable {
            AccountFill(string(), list { string() to (string() to string()) }.toMap(),
              list { FillSessions(long(), list(BlobReader::string)) })
          })
      }
      val requests = list { UsageAccessRequest(string(), string(), string()) }
      UsageSummary(contract, readAt, range, buckets, scans, requests, text(), bool())
    }
    end()
    UsageSnapshot(accounts, summary, sources, failed)
  }
}
