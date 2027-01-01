package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.wire.JsonReader

enum class PullAction(val wire: String) {
  Merge("merge"), Ready("ready"), Draft("draft"), Close("close"), Reopen("reopen"),
  EnableAutoMerge("enable-auto-merge"), DisableAutoMerge("disable-auto-merge"), UpdateBranch("update-branch"),
  Revert("revert"), DeleteBranch("delete-branch"), ApproveWorkflows("approve-workflows")
}

enum class PullMethod(val wire: String) {
  Merge("merge"), Squash("squash"), Rebase("rebase"), FastForward("fast-forward")
}

data class PullTarget(
  val ref: PullRequestRef,
  val accountId: String?,
  val viewer: String?,
  val headSha: String,
  val headBranch: String,
  val baseBranch: String,
  val headRepository: String?,
)

data class PullControls(
  val actions: Set<PullAction> = emptySet(),
  val merge: Set<PullMethod> = emptySet(),
  val update: Set<PullMethod> = emptySet(),
  val labels: Boolean = false,
  val reviewers: Boolean = false,
  val viewed: Boolean = false,
  val autoMerge: Boolean? = null,
) {
  fun methods(action: PullAction) = when (action) {
    PullAction.Merge, PullAction.EnableAutoMerge -> merge
    PullAction.UpdateBranch -> update
    else -> emptySet()
  }
}

internal class ControlReader {
  private var actions = emptyList<String>()
  private var permitted = emptyList<String>()
  private var methods = emptyList<String>()
  private val merge = mutableSetOf<PullMethod>()
  private var update = emptyList<String>()
  private var allowedUpdate = emptyList<String>()
  private var delete = false
  private var viewed = false
  private var labels = false
  private var allowLabels = true
  private var reviewers = false
  private var allowReviewers = false
  var autoMerge: Boolean? = null

  fun read(reader: JsonReader, field: String, viewer: Boolean) = with(reader) {
    if (readNull()) return@with
    when (field) {
      "actions" -> if (viewer) permitted = items(64) { id() } else actions = items(64) { id() }
      "updateMethods" -> if (viewer) allowedUpdate = items(64) { id() } else update = items(64) { id() }
      "labels" -> if (viewer) allowLabels = readBoolean() else labels = readBoolean()
      "requestReviewers" -> if (viewer) allowReviewers = readBoolean() else skipValue()
      "reviewers" -> if (viewer) skipValue() else {
        var request = false
        var list = false
        fields {
          when (it) {
            "request" -> request = readBoolean()
            "listCandidates" -> list = readBoolean()
            else -> skipValue()
          }
        }
        reviewers = request && list
      }
      "mergeMethods" -> if (viewer) skipValue() else methods = items(64) { id() }
      "viewedFiles" -> if (viewer) skipValue() else viewed = readString() in setOf("host", "environment")
      "deleteBranch" -> if (viewer) skipValue() else delete = readBoolean()
      else -> skipValue()
    }
  }

  fun mergeCapabilities(reader: JsonReader) = reader.fields { field ->
    val method = PullMethod.entries.find { it.wire == field }
    if (method == null) reader.skipValue() else if (!reader.readNull() && reader.readBoolean()) merge += method
  }

  fun build(entry: PullRequestEntry, approvals: Int?): PullControls {
    val merging = merge.filterTo(mutableSetOf()) { it.wire in methods }
    val updating = setOf(PullMethod.Merge, PullMethod.Rebase).filterTo(mutableSetOf()) {
      it.wire in update && it.wire in allowedUpdate
    }
    val ready = entry.state == PullRequestState.Open
    val enabled = PullAction.entries.filterTo(mutableSetOf()) { action ->
      action.wire in actions && action.wire in permitted && when (action) {
        PullAction.Merge -> ready && entry.mergeability != "conflicting" && merging.isNotEmpty()
        PullAction.EnableAutoMerge -> ready && autoMerge == false && merging.isNotEmpty()
        PullAction.DisableAutoMerge -> entry.open && autoMerge == true
        PullAction.UpdateBranch -> entry.open && updating.isNotEmpty()
        PullAction.Ready -> entry.state == PullRequestState.Draft
        PullAction.Draft -> ready
        PullAction.Close -> entry.open
        PullAction.Reopen -> entry.state == PullRequestState.Closed
        PullAction.Revert -> entry.state == PullRequestState.Merged
        PullAction.DeleteBranch -> !entry.open && delete
        PullAction.ApproveWorkflows -> entry.open && (approvals ?: 0) > 0
      }
    }
    return PullControls(enabled, merging, updating, labels && allowLabels, entry.open && reviewers && allowReviewers, viewed, autoMerge)
  }
}

internal data class PullAccount(val id: String, val viewer: String)

internal fun PullRequestCodec.account(ref: PullRequestRef, text: String) = decodePulls(text) {
  var account: String? = null
  var viewer: String? = null
  var host: String? = null
  fields {
    when (it) {
      "accountId" -> account = id()
      "viewer" -> viewer = id()
      "host" -> host = id()
      else -> skipValue()
    }
  }
  if (!ref.key.host.equals(host, true)) fail("wrong host")
  PullAccount(account ?: fail("missing account"), viewer ?: fail("missing viewer"))
}

data class PullCandidate(val id: String, val name: String, val kind: String?, val selected: Boolean)
data class PullCandidates(val items: List<PullCandidate>, val truncated: Boolean)

internal fun PullRequestCodec.candidates(text: String, reviewers: Boolean) = decodePulls(text) {
  var options: List<PullCandidate>? = null
  var truncated = false
  fields {
    when (it) {
      "truncated" -> truncated = readBoolean()
      "candidates" -> options = items(4096) {
        var name: String? = null
        var identifier: String? = null
        var kind: String? = null
        var selected: Boolean? = null
        fields { field ->
          when {
            field == (if (reviewers) "login" else "name") -> name = id()
            field == (if (reviewers) "isRequested" else "isApplied") -> selected = readBoolean()
            reviewers && field == "id" -> identifier = id()
            reviewers && field == "kind" -> kind = id()
            else -> skipValue()
          }
        }
        val label = name ?: fail("missing name")
        if (reviewers && kind != "team" && kind != "user") fail("invalid reviewer")
        PullCandidate(if (reviewers) identifier ?: fail("missing id") else label, label, kind, selected ?: fail("missing state"))
      }
      else -> skipValue()
    }
  }
  PullCandidates(options ?: fail("missing candidates"), truncated)
}

internal fun PullRequestCodec.viewed(text: String) = decodePulls(text) {
  var paths: Set<String>? = null
  fields {
    if (it != "files") skipValue() else paths = items(10000) {
      var path: String? = null
      var viewed = false
      fields { field ->
        when (field) {
          "path" -> path = id()
          "state" -> viewed = readString() == "viewed"
          else -> skipValue()
        }
      }
      path?.takeIf { viewed }
    }.filterNotNullTo(mutableSetOf())
  }
  paths ?: fail("missing files")
}
