package dev.deepu.fast.app.commands

import dev.deepu.fast.core.commands.BuiltIn
import dev.deepu.fast.core.commands.Kind
import dev.deepu.fast.core.commands.Suggestion

internal object CommandWords {
  fun badge(kind: Kind) = when (kind) {
    Kind.Command -> "Command"
    Kind.Skill -> "Skill"
    Kind.File -> "File"
    Kind.Folder -> "Folder"
  }

  fun detail(item: Suggestion) = when (item.action) {
    BuiltIn.Model -> "Switch model"
    BuiltIn.Side -> "Ask a question in a side chat"
    BuiltIn.Btw -> "Same as /side"
    BuiltIn.Clear -> "Start a fresh session"
    BuiltIn.Usage -> "Show usage limits"
    null -> item.description.ifEmpty { if (item.kind == Kind.Skill) "\$${item.name}" else "" }
  }
}
