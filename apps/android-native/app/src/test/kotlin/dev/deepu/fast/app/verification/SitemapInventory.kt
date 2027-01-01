package dev.deepu.fast.app.verification

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val app = File("src/main/kotlin/dev/deepu/fast/app")
private val userStore = File("../core/src/commonMain/kotlin/dev/deepu/fast/core/persist/UserStore.kt")
private val overlays = setOf("FastSheet", "FastMenu", "AnchoredMenu", "Popup", "Dialog", "DatePickerDialog", "TimePickerDialog")
private val navigation = setOf("RootTab", "AdminPage", "Setting", "SettingsPage", "DraftPanel", "MenuStep", "GitPage", "Management")
private val localNavigation = setOf("Editor", "Panel", "Detail", "Choice", "Mode", "Picker")
private val lex = Regex("""(?s)//[^\n]*|/\*.*?\*/|"{3}.*?"{3}|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])'|`[^`]+`|\w+|[^\s]""")

private fun tokens(source: String) = lex.findAll(source).map { it.value }
  .filterNot { it.startsWith("//") || it.startsWith("/*") }.map { it.trim('`') }.toList()

private class Inventory {
  val functions = mutableSetOf<String>()
  val surfaces = mutableListOf<String>()
  val calls = mutableListOf<String>()
  val destinations = mutableSetOf<String>()
  val violations = mutableListOf<String>()

  fun scan(file: String, source: String) {
    val words = tokens(source)
    val aliases = Regex("""(?m)^\s*import\s+[\w.]+\.(\w+)\s+as\s+(\w+)""").findAll(source)
      .associate { it.groupValues[2] to it.groupValues[1] }
    fun word(i: Int) = words.getOrNull(i).orEmpty()
    fun after(start: Int, open: String, close: String): Int {
      var depth = 1
      var cursor = start + 1
      while (depth > 0 && cursor < words.size) {
        when (word(cursor++)) {
          open -> depth++
          close -> depth--
        }
      }
      return cursor
    }
    val functionsByDepth = sortedMapOf<Int, String>()
    var depth = 0
    var declaration = -1
    for ((i, token) in words.withIndex()) {
      val next = word(i + 1)
      when (token) {
        "{" -> depth++
        "}" -> {
          functionsByDepth.remove(depth)
          depth--
        }
        "fun" -> {
          if (next == "interface") continue
          var cursor = i + 1
          if (next == "<") cursor = after(cursor, "<", ">")
          while (cursor < words.size && word(cursor) != "(") cursor++
          declaration = cursor - 1
          val name = word(declaration)
          functionsByDepth[depth] = name
          functions += name
          if (listOf("Screen", "Sheet", "Panel", "Popover").any(name::endsWith)) surfaces += name
        }
        "class", "object" -> {
          if (depth == 0) functionsByDepth.clear()
          if (word(i - 1) == "enum" && (next in navigation || next in localNavigation)) {
            val prefix = if (next in localNavigation) "$file.$next" else next
            var j = i + 2
            if (word(j) == "(") j = after(j, "(", ")")
            check(word(j++) == "{") { "Check navigation enum $next" }
            while (word(j) !in setOf("", ";", "}")) {
              destinations += "$prefix.${word(j++)}"
              if (word(j) == "(") j = after(j, "(", ")")
              if (word(j) == "{") j = after(j, "{", "}")
              if (word(j) == ",") j++
            }
          }
          var j = i + 2
          if (word(j) == "<") j = after(j, "<", ">")
          if (word(j) == "(") j = after(j, "(", ")")
          if (word(j) == ":") {
            do {
              j++
              while (word(j + 1) == ".") j += 2
              if ((aliases[word(j)] ?: word(j)) == "Route") destinations += "Route.$next"
              j++
              if (word(j) == "(") j = after(j, "(", ")")
            } while (word(j) == ",")
          }
        }
      }
      val owner = functionsByDepth.values.firstOrNull() ?: "topLevel"
      val symbol = aliases[token] ?: token
      if (symbol in overlays && i != declaration && (next == "(" || next == "{")) {
        val site = "$file.$owner:$symbol"
        calls += site
        if (symbol in setOf("Popup", "Dialog") && site !in setOf("FastSheet.SheetWindow:Dialog", "FastMenu.FastMenu:Popup")) violations += site
      }
      if (token == "\"Back to thread\"") violations += "$file.$owner:bottom Back"
      if (token == "opacity" && words.subList(i, minOf(i + 6, words.size)).joinToString("") == "opacity.snapTo(1f)" &&
        words.subList(maxOf(0, i - 5), i).joinToString("") != "scaleFactor==0f)") violations += "$file.$owner:release flash"
      if (token == "imePadding" && next == "(" && owner == "HomeScreen" && "FloatingDock" in words)
        violations += "$file.$owner:IME dock"
      if (token == "composerHeight" && owner in setOf("PickerWindow", "ModelPicker", "FastSheet"))
        violations += "$file.$owner:floating offset"
      if (symbol in setOf("FastSheet", "ModelPicker") && next == "(" && i != declaration) {
        val arguments = words.subList(i + 2, after(i + 1, "(", ")") - 1)
        if ("offset" in arguments || "bottomOffset" in arguments || "composerHeight" in arguments)
          violations += "$file.$owner:floating $symbol"
      }
      if (token == "parkConnect" && next == "(" && file == "UserStore" && owner == "readStartup")
        violations += "UserStore.readStartup:parkConnect"
    }
  }
}

private val inventory by lazy {
  Inventory().apply {
    app.walkTopDown().filter { it.extension == "kt" }.forEach { scan(it.nameWithoutExtension, it.readText()) }
  }
}

class SitemapInventoryTest {
  @Test fun everyDestinationAndEveryOverlayCallIsRegistered() {
    val nodes = AppSitemap.nodes
    val bindings = nodes.flatMap { it.bindings }
    val symbols = nodes.map { it.sourceSymbol } + bindings.filterNot { '.' in it }
    val keys = bindings.filter { '.' in it && ':' !in it }.toSet()
    val calls = bindings.filter { ':' in it }
    assertEquals(emptySet(), symbols.toSet() - inventory.functions, "Stale production symbols")
    assertEquals(emptySet(), inventory.surfaces.toSet() - symbols.toSet(), "Unregistered composables")
    assertEquals(mapOf("GuestShareSheet" to 2, "HandoffSheet" to 2),
      inventory.surfaces.groupingBy { it }.eachCount().filterValues { it > 1 }, "Review duplicate destination names")
    assertEquals(inventory.destinations, keys, "Missing ${inventory.destinations - keys}, stale ${keys - inventory.destinations}")
    assertEquals(inventory.calls.sorted(), calls.sorted(), "Missing ${inventory.calls - calls.toSet()}, stale ${calls - inventory.calls.toSet()}")
    println("${nodes.size} nodes, ${keys.size} navigation entries, ${inventory.surfaces.size} surfaces, ${calls.groupingBy { it.substringAfter(':') }.eachCount()}")
  }

  @Test fun everyEntryResolvesAndEveryNodeIsReachable() {
    val nodes = AppSitemap.nodes
    val ids = nodes.map { it.id }.toSet()
    assertEquals(nodes.size, ids.size)
    val reached = mutableSetOf("Launch", "Restore", "DeepLink", "Keyboard", "Share", "Notification", "Shortcut", "Widget")
    assertEquals(emptySet(), nodes.flatMap { it.entryPoints }.toSet() - ids - reached)
    assertTrue(nodes.all { it.title.isNotBlank() && it.requiredStates.isNotEmpty() })
    while (reached.addAll(nodes.filter { node -> node.entryPoints.any { it in reached } }.map { it.id })) Unit
    assertEquals(emptySet(), ids - reached)
  }

  @Test fun scannerSeesQualifiedAndAliasedCallsAndRepeatedSites() {
    val sample = Inventory()
    sample.scan("Other", """
      import androidx.compose.ui.window.Dialog as Window
      data class Extra(val action: () -> Unit) : Route
      @Composable fun ExtraPanel() {
        Window({}) {}
        dev.deepu.fast.app.ui.FastSheet(true, {}) {}
        FastSheet(true, {}) {}
        val example = "Popup("
      }
    """)
    assertEquals(setOf("Route.Extra"), sample.destinations)
    assertEquals(listOf("ExtraPanel"), sample.surfaces)
    assertEquals(listOf("Other.ExtraPanel:Dialog"), sample.violations)
    assertEquals(2, sample.calls.count { it == "Other.ExtraPanel:FastSheet" })
  }
}

private val EXPECTED_B3_VIOLATIONS = listOf(
  "FastPressFeedback.onAttach:release flash",
  "ThreadScreen.ThreadScreen:bottom Back",
  "AttachmentViews.DocumentChip:Dialog",
  "ImageViews.ImageViewer:Dialog",
  "LabsScreen.HostSwitch:Dialog",
  "AddProjectSheet.AddProjectSheet:Dialog",
  "PickerLayer.PickerWindow:Dialog",
  "Composer.SendChoices:Popup",
  "PickerLayer.PickerWindow:floating offset",
  "HomeScreen.HomeScreen:IME dock",
  "UserStore.readStartup:parkConnect",
)

class SurfaceGrammarLintTest {
  @Test fun newViolationsAreDetectedIndependentlyOfTheBaseline() {
    val sample = Inventory()
    sample.scan("Other", """
      fun HomeScreen() {
        Modifier.imePadding()
        FloatingDock()
        if (released) opacity.snapTo(1f)
        FastButton("Back to thread")
        FastSheet(true, close, Modifier.offset(y = 30.dp)) {}
        Popup {}
      }
    """)
    assertEquals(listOf("IME dock", "release flash", "bottom Back", "floating FastSheet", "Popup"),
      sample.violations.map { it.substringAfter(':') })
  }

  @Test fun betaThreeViolationsCanOnlyBeRemovedAlongWithTheirFixes() {
    val core = Inventory().apply { scan("UserStore", userStore.readText()) }
    assertEquals(EXPECTED_B3_VIOLATIONS.sorted(), (inventory.violations + core.violations).sorted())
  }
}
