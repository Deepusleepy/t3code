package dev.deepu.fast.core.views

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.issues.*
import dev.deepu.fast.core.pulls.*
import kotlin.test.*

class SavedViewsTest {
  private val issue = IssueFilter(search = " work ", computer = EnvironmentId("home"), projectId = ProjectId("p"),
    labels = setOf("bug", "urgent"), assignee = "jo", involvement = Involvement.Assigned, sort = IssueSort.Created)
  private val pull = PullSearch(text = " work ", repository = "garden/mobile", status = PullStatus.NeedsReview,
    filters = PullFilters(PullInvolvement.Reviewer, checks = ChecksState.Failing, label = "bug"))

  @Test fun matchingIgnoresWhitespaceAndLabelOrderButIncludesHostProjectAndFilters() {
    val labels = mutableSetOf("urgent", "bug")
    val view = SavedViewsStore().save("a", " Triage ", ViewScope.Issue(issue.copy(labels = labels))).views.single()
    labels.clear()
    assertEquals("Triage", view.name)
    assertTrue(view.matches(ViewScope.Issue(issue.copy(search = "work"))))
    for (other in listOf(issue.copy(labels = emptySet()), issue.copy(projectId = null), issue.copy(computer = null),
      issue.copy(assignee = null), issue.copy(sort = IssueSort.Comments), issue.copy(involvement = Involvement.Mentioned))) {
      assertFalse(view.matches(ViewScope.Issue(other)))
    }
    assertFalse(view.matches(ViewScope.PullRequest(pull)))
  }

  @Test fun editingOneListNeverChangesTheOtherOrAnEarlierSnapshot() {
    val initial = SavedViewsStore().save("i", "Work", ViewScope.Issue(issue)).save("p", "Work", ViewScope.PullRequest(pull))
    val updated = initial.rename("p", "Review").update("p", ViewScope.PullRequest(pull.copy(status = PullStatus.Open)))
    val view = updated.forScope(ViewScope.PullRequest(pull)).single()
    assertEquals("Review", view.name)
    assertFalse(view.matches(ViewScope.PullRequest(pull)))
    assertTrue(view.matches(ViewScope.PullRequest(pull.copy(text = "work", status = PullStatus.Open))))
    assertFalse(view.matches(ViewScope.PullRequest(pull.copy(status = PullStatus.Open, filters = PullFilters()))))
    assertEquals(initial.views.take(1), updated.delete("p").views)
    assertTrue(initial.views.last().matches(ViewScope.PullRequest(pull)))
    assertFailsWith<IllegalArgumentException> { initial.update("p", ViewScope.Issue(issue)) }
    for (invalid in listOf(" ", " woRK ", "a".repeat(81))) {
      assertFailsWith<IllegalArgumentException> { initial.save("new", invalid, ViewScope.Issue(issue)) }
    }
  }
}
