package dev.deepu.fast.core.newthread

import kotlin.test.Test
import kotlin.test.assertEquals

/** Which of a host's errors to a launch prove that it started nothing. The errors are as upstream's contracts encode them. */
class LaunchErrorTest {
  private fun failedDuring(operation: String, why: String) =
    """{"_tag":"OrchestrationV2ThreadLaunchError","commandId":"c","projectId":"p","message":"Failed to launch thread","cause":{"name":"ThreadLaunchError","message":"Thread launch c failed during $operation.","cause":$why}}"""

  private fun checked(name: String) =
    """{"_tag":"OrchestrationV2ThreadLaunchError","commandId":"c","projectId":"p","message":"Say why","cause":{"name":"$name","message":"Say why"}}"""

  private fun because(name: String) = """{"name":"$name","message":"Say why","cause":{"name":"Error","message":"deep"}}"""

  private fun proves(raw: String?) = LaunchError.of(raw).let { listOf(it.provesNothingStarted(sentBefore = false, tried = false), it.provesNothingStarted(sentBefore = true, tried = false)) }

  @Test
  fun onlyTheOrchestratorsOwnNoProvesItOnARetryAndEveryCheckBeforeTheThreadIsMadeProvesItTheFirstTime() {
    val always = listOf(failedDuring("create-thread", because("OrchestratorCommandRejectedError")), failedDuring("create-thread", because("OrchestratorCommandPreviouslyRejectedError")))
    val firstTime =
      listOf(
        failedDuring("resolve-project", "\"Project not found.\""), failedDuring("read-receipt", because("SqlError")), failedDuring("provision-worktree", because("GitCommandError")),
        checked("ThreadManagementProviderInstanceDisabledError"), checked("AttachmentClaimError"), checked("ThreadLaunchBaseRefRequiredError"),
      )
    val never =
      listOf(
        failedDuring("create-thread", because("OrchestratorProjectionError")), failedDuring("create-thread", because("SqlError")), failedDuring("create-thread", because("OrchestratorThreadAlreadyExistsError")),
        failedDuring("verify-thread", because("SqlError")), failedDuring("update-thread", because("OrchestratorCommandRejectedError")), failedDuring("dispatch-message", because("OrchestratorCommandRejectedError")),
        checked("ServerRuntimeStartupError"), """{"_tag":"OrchestrationV2ThreadLaunchError","message":"Failed to launch thread"}""", """{"_tag":"SomethingNew"}""", "not json", null,
      )
    for (raw in always) assertEquals(listOf(true, true), proves(raw), raw)
    for (raw in firstTime) assertEquals(listOf(true, false), proves(raw), raw)
    for (raw in never) assertEquals(listOf(false, false), proves(raw), raw)
  }

  @Test
  fun aRepeatedNoProvesNothingOnceAnotherRequestForTheThreadWentFirst() {
    val repeated = LaunchError.of(failedDuring("create-thread", because("OrchestratorCommandPreviouslyRejectedError")))
    assertEquals(false, repeated.provesNothingStarted(sentBefore = true, tried = true))
  }

  @Test
  fun theHostsReasonIsShownInsteadOfItsGeneralWords() {
    assertEquals("Say why", LaunchError.of(failedDuring("create-thread", because("OrchestratorCommandRejectedError"))).words)
    assertEquals("Project not found.", LaunchError.of(failedDuring("resolve-project", "\"Project not found.\"")).words)
    assertEquals("Say why", LaunchError.of(checked("AttachmentClaimError")).words)
  }

  @Test
  fun onlyAHostThatCouldNotUseTheBranchRefusesTheBase() {
    val refusing = listOf("ThreadLaunchBaseRefError", "ThreadLaunchBaseRefRequiredError", "ThreadLaunchBranchExistsError", "ThreadLaunchNotRepositoryError").filter { LaunchError.of(checked(it)).refusesBase }
    assertEquals(listOf("ThreadLaunchBaseRefError", "ThreadLaunchBaseRefRequiredError"), refusing)
  }
}
