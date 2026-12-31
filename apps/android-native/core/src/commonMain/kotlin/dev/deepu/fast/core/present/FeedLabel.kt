package dev.deepu.fast.core.present

/**
 * What a feed label says, as facts. Core builds no words; the app chooses them.
 * [Said] is text the host or the agent wrote (a title, a command, a path or a thought line), shown as given.
 */
sealed interface FeedLabel {
  data class Said(val text: String) : FeedLabel

  data class StoppedBeforeApproval(val tool: String?) : FeedLabel

  /** Reasoning with no line to show: still thinking when [live], else [count] finished thoughts in one row. */
  data class Thought(val live: Boolean, val count: Int) : FeedLabel

  /** The run is waiting on [agents] working subagents. */
  data class WaitingOn(val agents: Int) : FeedLabel

  /** A finished group of steps: its one or two leading actions, then how many [others] it also did. */
  data class Tally(val first: Steps, val second: Steps?, val others: Int) : FeedLabel

  /** One command in [state], by its program name, or null when no program name can be read from it. */
  data class Command(val program: String?, val state: CallState) : FeedLabel

  /** Read [path] (null when the tool named none), and [more] other files. */
  data class Read(val path: String?, val more: Int) : FeedLabel

  /** A search for [query] or for files matching [glob], within [target]. At least one is set. */
  data class Search(val query: String?, val glob: String?, val target: String?) : FeedLabel

  /** [path] and [more] other files. */
  data class Files(val path: String, val more: Int) : FeedLabel

  /** [path], the one file a change [created] or edited, in [state]. */
  data class FileChanged(val created: Boolean, val path: String, val state: CallState) : FeedLabel

  /** A command in [state], by the provider's own description of it. */
  data class Described(val text: String, val state: CallState) : FeedLabel

  /** Changed [files] files; [file] names the one when there is one. */
  data class Changed(val file: String, val files: Int) : FeedLabel

  data class SwitchedTo(val model: String) : FeedLabel

  /** Context compaction in [state]; the token counts are set only when the host reported both. */
  data class Compaction(val state: CompactionState, val beforeTokens: Long?, val afterTokens: Long?) : FeedLabel

  /** An item of a type this build does not know, by its wire [type]. */
  data class Unknown(val type: String) : FeedLabel

  /** A fixed phrase for an item that carries no words of its own. */
  enum class Stock : FeedLabel {
    NewSession,
    Command,
    WebSearch,
    FileSearch,
    ToolCall,
    ApprovalRequested,
    InputRequested,
    InterruptRequested,
    RunInterrupted,
    UsageLimit,
    ProviderError,
    Handoff,
    Fork,
    ThreadCreated,
    FeedbackRequest,
    MoveThread,
    LinkAccount,
    ProposedPlan,
    UserMessage,
    AssistantMessage,
    Subagent,
    ThreadMoved,
  }
}

/** [count] steps of one [action]; for reads and edits it counts files. */
data class Steps(val action: WorkAction, val count: Int)

enum class WorkAction { Read, Edit, Command, ThreadCreate, WebSearch, FileSearch, CodeSearch, Tool, Update }

enum class CallState { Running, Ran, Failed, Declined, Stopped }

enum class CompactionState { Running, Done, Failed, Stopped }
