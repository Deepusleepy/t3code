package dev.deepu.fast.app.thread

import dev.deepu.fast.core.present.SetupModel
import dev.deepu.fast.core.present.SetupStage
import dev.deepu.fast.core.setup.SetupProgress
import dev.deepu.fast.core.setup.SetupStep
import dev.deepu.fast.core.setup.StepKind
import dev.deepu.fast.core.setup.StepStatus

object SetupWords {
  fun title(setup: SetupModel, progress: SetupProgress?): String {
    val what = if (setup.worktree) "Worktree" else "Workspace"
    return when (setup.stage) {
      SetupStage.Preparing -> "Setting up ${what.lowercase()}…"
      SetupStage.Started ->
        when {
          progress?.running == true -> "Running setup script…"
          progress?.steps?.any { it.kind == StepKind.Script && it.status == StepStatus.Failed } == true -> "Setup script failed"
          else -> "$what setup failed"
        }
      SetupStage.Failed -> "$what setup failed"
      SetupStage.Stopped -> "$what setup stopped"
    }
  }

  fun step(step: SetupStep): String =
    when (step.kind) {
      StepKind.CheckProject -> "Check project and base branch"
      StepKind.Fetch -> "Fetch base branch"
      StepKind.Checkout -> "Check out files"
      StepKind.Submodules -> "Init submodules"
      StepKind.Script -> step.name ?: "Run setup script"
      StepKind.Other -> "Another step"
    }

  fun status(step: SetupStep): String =
    when (step.status) {
      StepStatus.Pending -> "Waiting"
      StepStatus.Running -> step.percent?.let { "$it%" } ?: "Running"
      StepStatus.Done -> "Done"
      StepStatus.Skipped -> "Skipped"
      StepStatus.Warning -> "Warning"
      StepStatus.Failed -> "Failed"
      StepStatus.Unknown -> ""
    }
}
