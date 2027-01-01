package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.changes.Omission
import dev.deepu.fast.core.changes.Side
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.WireFault
import kotlin.test.*
import kotlinx.coroutines.test.runTest

internal val mac = EnvironmentId("mac")
internal val msi = EnvironmentId("msi")
internal val project = ProjectId("p")
internal val key = PullRequestKey("github.com", "org/repo", 7)
internal val target = PullRequestRef(mac, project, key)
internal val entryJson = """
  {"title":"Fix \"quotes\"","repository":"org/repo","number":7,"provider":"github","projectId":"p",
   "projectTitle":"Repo","url":"https://github.com/org/repo/pull/7","author":{"login":"Pat","avatarUrl":null,"name":null},
   "headBranch":"work","baseBranch":"main","isDraft":true,"state":"open","mergeability":"unknown",
   "createdAt":"2026-12-30T02:00:00Z","updatedAt":"2026-12-31T03:00:00+01:00","additions":5,"deletions":2,
   "labels":[{"name":"bug","color":"ff5500"}],"reviewDecision":"review-required","visibility":"private"}
""".trimIndent()
internal val listJson = """
  {"entries":[${entryJson.dropLast(1)},"host":"GitHub.com","viewerReviewRequested":true,"checksState":"pending"}],
   "errors":[],"providers":[{"host":"github.com","configured":true,"projectIds":["p"]}],"truncated":false,
   "viewers":{"GitHub.COM":"pat"},"nextCursors":{},"future":{"nested":[[],true,null]}}
""".trimIndent()
internal val detailJson = """
  ${entryJson.dropLast(1)},"body":"a\nb","headSha":"sha","changedFiles":2,"capabilities":{"diff":true},
   "unresolvedThreadsBlockMerge":true,"viewer":"pat","reviewers":[{"login":"sam"}],
   "checks":[{"name":"test","status":"failure","attemptId":"job-2","required":true,"url":null},
             {"name":"lint","status":"success"},{"name":"build","status":"pending","unreported":true},
             {"name":"unknown","status":"pending","placeholder":true}]}
""".trimIndent()

class PullRequestsTest {
  private val page = PullRequestCodec.list(mac, listJson)
  private val original = page.entries.single()
  private val laptop = PullRequestSource(mac, page, true)
  private val remote = PullRequestSource(msi, page.copy(entries = listOf(original.on(msi).copy(viewer = "other"))), false)

  private fun PullRequestEntry.on(env: EnvironmentId, number: Int = 7, host: String = "github.com", repo: String = "ORG/Repo") =
    copy(ref = PullRequestRef(env, project, PullRequestKey(host, repo, number)))

  @Test fun decodesTheActualSplitWireShapes() {
    assertEquals(PullRequestState.Draft, original.state)
    assertEquals("Fix \"quotes\"", original.title)
    assertEquals(ChecksState.Pending, original.checksState)
    assertEquals(ReviewDecision.ReviewRequired, original.reviewDecision)
    assertEquals(86_400_000L, original.updatedAt.epochMs - original.createdAt.epochMs)
    assertEquals("bug", original.labels.single().name)
    assertEquals("private", original.visibility)
    val detail = PullRequestCodec.detail(target, detailJson)
    assertEquals("a\nb", detail.body)
    assertEquals(2, detail.changedFiles)
    assertTrue(detail.supportsDiff)
    assertEquals(true, detail.unresolvedThreadsBlockMerge)
    assertEquals("sam", detail.reviewers.single().login)
    assertEquals("job-2", detail.checks.checks.first().attemptId)
    assertEquals(CheckSummary(3, 1, 1, 0, 0, 1, true), detail.checks.summary)
    assertEquals(ChecksState.Failing, detail.entry.checksState)
    assertNull(PullRequestCodec.checks("null"))
    val nullable = detailJson.replace(""""diff":true""", """"diff":true,"deleteBranch":null,"labels":null,"viewedFiles":null,"updateMethods":null""")
      .replace(""""name":"lint"""", """"name":"lint","required":null,"placeholder":null,"unreported":null""")
      .dropLast(1) + ""","observedAt":null,"workflowApprovalsRequired":null,"autoMergeEnabled":null,"mergeCapabilities":{"fast-forward":null}}"""
    assertEquals(detail, PullRequestCodec.detail(target, nullable))
  }

  @Test fun placeholdersNeverPassAndMissingRequiredRunsStayPending() {
    fun summary(runs: String) = PullRequestCodec.checks("""{"state":"open","checks":[$runs]}""")!!.summary
    val success = """{"name":"ok","status":"success"}"""
    assertNull(summary("").state)
    assertNull(summary("""{"name":"test","status":"skipped"},{"name":"review","status":"neutral"}""").state)
    assertNull(summary("""$success,{"name":"more","placeholder":true,"status":"success"}""").state)
    assertNull(summary("""{"name":"new","status":"future"}""").state)
    assertEquals(ChecksState.Passing, summary(success).state)
    assertEquals(ChecksState.Pending, summary("""$success,{"name":"ci","status":"pending","unreported":true}""").state)
    assertEquals(ChecksState.Failing, summary("""{"name":"ci","status":"cancelled"}""").state)
    assertEquals(1, summary("""{"name":"ci","status":"action-required"}""").actionRequired)
  }

  @Test fun currentApproversAndExplicitConfirmationOverrideIncompleteHistory() {
    val activity = PullRequestCodec.activity("""
      {"comments":[
        {"id":"1","kind":"review","body":"","author":{"login":"old"},"reviewState":"APPROVED","createdAt":"2026-01-01T00:00:00Z"},
        {"id":"2","kind":"review","body":"","author":{"login":"Pat"},"reviewState":"approved","approvalConfirmed":true,"createdAt":"2026-01-01T00:00:00Z"},
        {"id":"3","kind":"review","body":"","author":{"login":"PAT"},"reviewState":"COMMENTED","createdAt":"2026-03-01T00:00:00Z"},
        {"id":"4","kind":"review","body":"","author":{"login":"no"},"reviewState":"APPROVED","approvalConfirmed":false,"createdAt":"2026-03-01T00:00:00Z"},
        {"id":"5","kind":"review","body":"","author":{"login":"max"},"reviewState":"changes-requested","createdAt":"2026-04-01T00:00:00Z"},
        {"id":"6","kind":"review","body":"","author":{"login":"Max"},"reviewState":"approved","createdAt":"2026-03-01T00:00:00Z"}],
       "commits":[{"committedDate":"2026-02-01T00:00:00Z"}],"currentApprovers":[{"login":"Sam"}],
       "commentCount":18,"commentsTruncated":true,"reviewThreadsTruncated":true,
       "reviewThreads":[{"id":"t","path":" a.kt ","side":"left","line":5,"isResolved":false,"isOutdated":true,
         "comments":[{"id":"reply","body":"Hi","reviewUrl":"review"}],"commentCount":3,"nextCommentsCursor":"more"}],
       "overviewThreads":[{"id":"o","path":null,"line":null,"side":"right","isResolved":true,"canResolve":null,"commentCount":null,"comments":[]}]}
    """)
    assertEquals(listOf("Pat", "Sam"), activity.approvers.map { it.login })
    assertTrue(activity.commentsTruncated && activity.reviewThreadsTruncated)
    assertEquals(18, activity.commentCount)
    assertEquals(1, activity.unresolvedCount)
    val review = activity.reviewThreads.single()
    assertEquals(Side.Old, review.side)
    assertEquals(" a.kt ", review.path)
    assertEquals(5, review.line)
    assertEquals("review", review.comments.single().reviewUrl)
    assertEquals("more", review.nextCommentsCursor)
    assertNull(activity.overviewThreads.single().path)
  }

  @Test fun filtersBeforeDedupAndPrefersAReachableCopyEvenWithAnOlderTimestamp() {
    val saved = remote.copy(page = remote.page.copy(entries = listOf(remote.page.entries.single().copy(updatedAt = Timestamp(Long.MAX_VALUE)))))
    val sources = listOf(saved, laptop)
    val winner = PullRequestAggregator.rows(sources).single()
    assertEquals(mac, winner.entry.ref.environment)
    assertEquals("pat", winner.entry.viewer)
    assertEquals(2, winner.sources.size)
    assertEquals(winner, PullRequestAggregator.rows(sources.reversed()).single())
    assertEquals(msi, PullRequestAggregator.rows(sources, PullRequestFilter(computer = msi)).single().entry.ref.environment)
    assertEquals(1, PullRequestAggregator.rows(sources, PullRequestFilter(repository = "GITHUB.COM/org/REPO", authored = true)).size)
    assertTrue(PullRequestAggregator.rows(listOf(saved), PullRequestFilter(authored = true)).isEmpty())
    assertTrue(PullRequestAggregator.rows(sources, PullRequestFilter(repository = "elsewhere")).isEmpty())
  }

  @Test fun repositoryCoverageRequiresSuccessfulListingAndMatchingViewerForPersonalViews() {
    val online = laptop.copy(page = page.copy(entries = emptyList()), projects = mapOf(project to "ssh.alias/Org/Repo"))
    val sources = listOf(remote, online)
    assertTrue(PullRequestAggregator.rows(sources).isEmpty())
    assertTrue(PullRequestAggregator.rows(sources, PullRequestFilter(PullsFilter.NeedsReview)).single().stale)
    val sameViewer = online.copy(page = online.page.copy(viewers = mapOf("github.com" to "OTHER")))
    assertTrue(PullRequestAggregator.rows(listOf(remote, sameViewer), PullRequestFilter(PullsFilter.NeedsReview)).isEmpty())
    val failed = online.copy(page = online.page.copy(errors = listOf(PullRequestError(project, "offline", null))))
    assertFalse(PullRequestAggregator.rows(listOf(failed, remote)).single().online)
    assertTrue(PullRequestAggregator.rows(sources, PullRequestFilter(computer = msi)).single().stale)
  }

  @Test fun sortsAcrossForgesAndDoesNotTreatClosedDraftsAsOpen() {
    val entries = listOf(
      original.on(mac, 9).copy(state = PullRequestState.Closed, updatedAt = Timestamp(1)),
      original.on(mac, 8).copy(state = PullRequestState.Merged, updatedAt = Timestamp(1)),
      original.on(mac, host = "other.com").copy(state = PullRequestState.Open, viewerReviewRequested = false, createdAt = Timestamp(Long.MAX_VALUE)),
      original,
    )
    fun rows(state: PullsFilter, sort: PullsSort = PullsSort.Updated) =
      PullRequestAggregator.rows(listOf(laptop.copy(page = page.copy(entries = entries))), PullRequestFilter(state, sort = sort))
    assertEquals(listOf(8, 9), rows(PullsFilter.MergedOrClosed).map { it.entry.key.number })
    assertEquals(2, rows(PullsFilter.Open).size)
    assertEquals(4, rows(PullsFilter.All).size)
    assertEquals(8, rows(PullsFilter.All, PullsSort.Oldest).first().entry.key.number)
    assertEquals("other.com", rows(PullsFilter.All, PullsSort.Created).first().entry.key.host)
    assertEquals(key, rows(PullsFilter.Draft).single().entry.key)
    assertEquals(key, rows(PullsFilter.NeedsReview).single().entry.key)
    assertEquals(PullRequestState.Merged, PullRequestCodec.list(mac, listJson.replace("\"open\"", "\"merged\"")).entries.single().state)
  }

  @Test fun linkedThreadIdsStayScopedAndDismissedOrArchivedLinksAreExcluded() {
    val local = ThreadRef(mac, ThreadId("t"))
    val other = ThreadRef(msi, ThreadId("t"))
    val links = PullRequestCodec.threadLinks(local, """
      [{"host":"GITHUB.com","repository":"ORG/REPO","number":7,"url":"pr","source":"agent","reviewTarget":true,
        "snapshot":{"state":"open","headBranch":"a","baseBranch":"b","title":"Fix","checksState":"passing"},"watch":{"passed":true}}]
    """)
    assertEquals(ChecksState.Passing, links.single().snapshot?.checksState)
    val all = links + links.single().copy(thread = other) + links.single().copy(thread = ThreadRef(mac, ThreadId("hidden")), source = "stack-dismissed")
    assertEquals(listOf(local, other), PullRequestAggregator.rows(listOf(remote, laptop), links = all).single().linkedThreads)
    assertEquals(listOf(local, other), PullRequestAggregator.rows(listOf(laptop), links = all).single().linkedThreads)
    val server = PullRequestCodec.linkedThreads(msi, """
      {"threads":[{"id":"x","projectId":"p","title":"archived","archivedAt":"2026-01-01T00:00:00Z"},
        {"id":"t","projectId":"p","title":"ready","archivedAt":null},{"id":"z","projectId":"p","title":"hidden"}]}
    """)
    assertEquals(listOf(other), PullRequestAggregator.linkedThreads(server) { it.threadId.value != "z" })
  }

  @Test fun diffPostKeepsTheRouteAndPatchUsesTheExistingChangesViewer() = runTest {
    val request = PullRequestDiffRequest(target, "next", " a\"b ").post(Origin("https", "host.test", 8443))
    assertEquals("https://host.test:8443/api/pull-requests/diff", request.url)
    assertEquals("POST", request.method)
    assertEquals("""{"projectId":"p","host":"github.com","repository":"org/repo","number":7,"path":" a\"b "}""", request.body)
    val patch = "diff --git a/old b/new\n--- a/old\n+++ b/new\n@@ -1 +1,2 @@\n-old\n+new\n+line\n"
    val diff = PullRequestCodec.diff("""{"patch":${JsonWriter.quote(patch)},"nextCursor":"p2","truncated":true,"withheldFilesReadable":true,
      "omittedFileStats":[{"path":"large","additions":100,"deletions":7}]}""")
    assertEquals("p2", diff.nextCursor)
    assertTrue(diff.truncated && diff.withheldFilesReadable)
    val file = diff.files.first()
    assertEquals("old", file.info.previousPath)
    assertEquals("new", file.info.path)
    assertEquals(2, file.info.additions)
    assertEquals(1, file.info.deletions)
    assertEquals(2, file.patch!!.hunks.single().lines.last().new)
    assertEquals(Omission.Truncated, diff.files.last().patch!!.omission)
    assertEquals(100, diff.files.last().info.additions)
  }

  @Test fun rejectsOversizeWrongTargetAndMalformedPagesBeforeTheyReplaceCachedState() {
    assertFailsWith<WireFault> { PullRequestCodec.list(mac, listJson + "x") }
    assertFailsWith<WireFault> { PullRequestCodec.list(mac, "{}") }
    assertFailsWith<WireFault> { PullRequestCodec.list(mac, listJson.replace("\"number\":7", "\"number\":0")) }
    assertFailsWith<WireFault> { PullRequestCodec.detail(target.copy(projectId = ProjectId("other")), detailJson) }
    assertFailsWith<WireFault> { PullRequestCodec.activity(" ".repeat(MAX_REPLY + 1)) }
  }

  @Test fun incompleteDetailAndDiscussionAreNotEmptySuccesses() {
    assertFailsWith<WireFault> { PullRequestCodec.detail(target, detailJson.replace("\"checks\"", "\"future\"")) }
    assertFailsWith<WireFault> { PullRequestCodec.activity("""{"comments":[],"commentCount":0,"commentsTruncated":false,"commits":[]}""") }
    assertFailsWith<WireFault> { PullRequestCodec.activity("""{"comments":[],"commentCount":0,"commentsTruncated":false,"reviewThreads":[]}""") }
  }

  @Test fun explicitNullOptionalIdsDoNotDiscardTheEntireResult() {
    val detail = PullRequestCodec.detail(target, detailJson.replace("\"sha\"", "null").replace("\"job-2\"", "null"))
    assertNull(detail.headSha)
    assertNull(detail.checks.checks.first().attemptId)
    val activity = PullRequestCodec.activity("""{"comments":[],"commentCount":0,"commentsTruncated":false,"commits":[],
      "reviewThreads":[{"id":"x","comments":[],"path":"a","side":"right","nextCommentsCursor":null}]}""")
    assertNull(activity.reviewThreads.single().nextCommentsCursor)
  }

  @Test fun matchingHeaderForWithheldAdditionIsNotAnEmptyFile() = runTest {
    val patch = "diff --git a/large b/large\nnew file mode 100644\ndiff --git a/empty b/empty\nnew file mode 100644\n" +
      "diff --git a/cut b/cut\n@@ -1 +1 @@\n-one\n"
    val diff = PullRequestCodec.diff("""{"patch":${JsonWriter.quote(patch)},"nextCursor":null,"truncated":true,
      "omittedFileStats":[{"path":"large","additions":100,"deletions":0}],"withheldFilesReadable":true}""")
    assertEquals(100, diff.files.first().info.additions)
    assertEquals(setOf("large"), diff.withheldPaths)
    assertEquals(listOf(Omission.Truncated, Omission.NoText, Omission.Truncated), diff.files.map { it.patch?.omission })
  }
}
