package dev.deepu.fast.app.admin

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.admin.*

private fun secretCommand(value: String) = value.contains("://") || value.contains('?') || value.contains('=') || value.contains(" --")

private class Editor(val row: AdminRow, val server: McpServer? = null, val remove: Boolean = false)

@Composable
fun McpServersScreen(store: AdminStore, modifier: Modifier = Modifier, onBack: (() -> Unit)? = null) {
  val rows = adminRows(store, AdminPage.Servers)
  var editor by remember { mutableStateOf<Editor?>(null) }
  AdminList("MCP servers", rows, store, modifier, onBack) { visible ->
    items(visible, key = { "host:" + it.host.owner.env.value }) { row ->
      GroupedCard {
        GroupedRow(row.host.label, trailing = {
          if (row.host.canManage) FastButton("Add server", ButtonTone.Primary, { editor = Editor(row) }, enabled = row.writable)
        })
        if (row.servers.isEmpty() && !row.busy && row.problem == null) {
          Txt("No servers configured in T3.", Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(16.dp))
        }
        for (server in row.servers) {
          GroupedDivider()
          Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Txt(server.name, Fast.type.bodyMedium, Fast.colors.foreground, Modifier.weight(1f))
              FastSwitch(server.enabled, { store.save(row, server.copy(enabled = it), server) },
                Modifier.semantics { contentDescription = server.name + " enabled" }, enabled = row.writable)
            }
            Txt(server.summary, Fast.type.footnoteMono, Fast.colors.foreground)
            if (server.variables.isNotEmpty()) {
              val keys = server.variables.joinToString { it.name }
              Txt(if (server.type == Transport.Command) "Environment · $keys" else "Headers · $keys",
                Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(top = 6.dp))
            }
            if (row.host.canManage) Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              FastButton("Edit", ButtonTone.Secondary, { editor = Editor(row, server) }, enabled = row.writable)
              FastButton("Remove", ButtonTone.Danger, { editor = Editor(row, server, true) }, enabled = row.writable)
            }
          }
        }
        for (agent in row.agents) {
          GroupedDivider()
          GroupedRow(agent.name, subtitle = agent.source + " · " + when {
            agent.legacySse -> "Legacy SSE is unsupported"
            else -> agent.summary ?: "Managed by agent"
          })
        }
      }
    }
  }
  val active = editor ?: return
  if (rows.none { it === active.row }) return
  val original = active.server
  val dismiss = { editor = null }
  if (active.remove && original != null) {
    ConfirmChange("Remove", original.name, active.row.host.label, "New sessions will stop using this server.", dismiss) {
      store.remove(active.row, original)
    }
  } else {
    ServerEditor(active.row, original, dismiss) {
      store.save(active.row, it, original)
      dismiss()
    }
  }
}

@Composable
private fun ServerEditor(row: AdminRow, original: McpServer?, dismiss: () -> Unit, submit: (McpServer) -> Unit) {
  var name by remember { mutableStateOf(original?.name.orEmpty()) }
  var type by remember { mutableStateOf(original?.type ?: Transport.Command) }
  var command by remember { mutableStateOf(original?.takeIf { it.type == Transport.Command }?.endpoint.orEmpty()) }
  var url by remember { mutableStateOf(original?.takeIf { it.type == Transport.Url }?.endpoint.orEmpty()) }
  var args by remember { mutableStateOf(original?.args.orEmpty()) }
  val env = remember { mutableStateListOf<McpVariable>().apply { if (original?.type == Transport.Command) addAll(original.variables) } }
  val headers = remember { mutableStateListOf<McpVariable>().apply { if (original?.type == Transport.Url) addAll(original.variables) } }
  var validate by remember { mutableStateOf(false) }
  val stdio = type == Transport.Command
  val variables = if (stdio) env else headers
  val endpoint = (if (stdio) command else url).trim()
  val draft = (original?.takeIf { it.type == type } ?: McpServer(name.trim(), type, endpoint))
    .copy(name = name.trim(), endpoint = endpoint, args = if (stdio) args else emptyList(),
      variables = variables.toList(), enabled = original?.enabled ?: true)
  val issue = when {
    original == null && row.servers.any { it.name == draft.name } -> "This computer already has a server with that name."
    else -> draft.validation()
  }
  AdminSheet(if (original == null) "Add MCP server" else "Edit " + original.name, dismiss) {
    Txt(row.host.label, Fast.type.footnoteMedium, Fast.colors.foregroundMuted)
    if (original == null) AdminInput("Server name", name) { name = it }
    AdminChoices(listOf("Command", "URL"), type.ordinal) { type = Transport.entries[it] }
    if (stdio) {
      AdminInput("Command", command, secret = secretCommand(command)) { command = it }
      args.forEachIndexed { index, value ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
          Box(Modifier.weight(1f)) {
            AdminInput("Argument " + (index + 1), value, secret = draft.argumentSummary(index) != value) {
              args = args.toMutableList().apply { set(index, it) }
            }
          }
          FastButton("Delete", ButtonTone.Secondary, { args = args.toMutableList().apply { removeAt(index) } })
        }
      }
      FastButton("Add argument", ButtonTone.Secondary, { args = args + "" })
    } else {
      AdminInput("Server URL", url, secret = '?' in url || '#' in url || '@' in url) { url = it }
    }
    variables.forEachIndexed { index, variable ->
      GroupedDivider()
      if (variable.redacted) {
        Txt(variable.name + " · Saved privately", Fast.type.footnoteMedium, Fast.colors.foreground)
      } else {
        AdminInput(if (stdio) "Environment key" else "Header name", variable.name) {
          variables[index] = variable.copy(name = it)
        }
      }
      AdminInput(if (variable.redacted) "Replace saved value" else "Value", variable.value, secret = true) {
        val saved = original?.variables?.find { saved -> saved.name == variable.name && saved.redacted }
        variables[index] = if (it.isEmpty() && saved != null) saved else variable.copy(value = it, sensitive = true, redacted = false)
      }
      FastButton(if (stdio) "Delete variable" else "Delete header", ButtonTone.Secondary, { variables.removeAt(index) })
    }
    FastButton(if (stdio) "Add variable" else "Add header", ButtonTone.Secondary, { variables.add(McpVariable("")) })
    if (validate && issue != null) Txt(issue, Fast.type.footnote, Fast.colors.dangerForeground)
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      FastButton("Cancel", ButtonTone.Secondary, dismiss, Modifier.weight(1f))
      FastButton("Save", ButtonTone.Primary, { if (issue == null) submit(draft) else validate = true }, Modifier.weight(1f))
    }
  }
}

@Composable
internal fun AdminInput(label: String, value: String, secret: Boolean = false, change: (String) -> Unit) {
  val colors = Fast.colors
  val shape = Fast.radius.fieldShape
  Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
    Txt(label, Fast.type.footnoteMedium, colors.foreground)
    BasicTextField(value, change, Modifier.fillMaxWidth().heightIn(min = 48.dp)
      .semantics { contentDescription = label }.background(colors.card, shape).border(1.dp, colors.iconMuted, shape),
      singleLine = true, textStyle = Fast.type.body.copy(color = colors.foreground),
      cursorBrush = SolidColor(colors.primaryText),
      keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text),
      visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
      decorationBox = { field -> Box(Modifier.padding(14.dp)) { field() } })
  }
}
