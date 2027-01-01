package dev.deepu.fast.app.verification

import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import kotlin.test.assertTrue

private val production by lazy {
  listOf(File("src/main/kotlin"), File("../core/src/commonMain/kotlin"))
    .flatMap { root -> root.walkTopDown().filter { it.extension == "kt" }.toList().also { check(it.isNotEmpty()) } }
    .groupBy { it.nameWithoutExtension }
}

private fun File.code(): String {
  val source = readText()
  val aliases = Regex("""(?m)^import [\w.]+\.(\w+) as (\w+)""").findAll(source)
    .associate { it.groupValues[2] to it.groupValues[1] }
  return tokens(source).joinToString("") { aliases[it] ?: it }
}

private fun source(file: String) = production.getValue(file).single { it.path.startsWith("src/") }.code()

private fun String.block(marker: String): String {
  val start = indexOf(marker)
  require(start >= 0) { "Missing $marker" }
  var cursor = start + marker.length - 1
  if (this[cursor] == '(') {
    var parentheses = 1
    while (parentheses > 0) {
      when (this[++cursor]) {
        '(' -> parentheses++
        ')' -> parentheses--
      }
    }
  }
  val begin = indexOf('{', cursor)
  var depth = 0
  for (i in begin until length) {
    when (this[i]) {
      '{' -> depth++
      '}' -> if (--depth == 0) return substring(begin + 1, i)
    }
  }
  error("Unclosed $marker")
}

internal fun chrome(surface: String, name: String) =
  AppSitemap.nodes.single { it.id == surface }.chrome.single { it.control == name }

class Beta5ChromeGrammarTest {
  @Before fun enabled() = assumeTrue(System.getProperty("fast.verifyBeta5Acceptance") == "true")

  @Test fun everySurfaceDeclaresItsChrome() {
    val exempt = setOf("Startup", "Recovery", "QrScanner", "SnoozeDate", "SnoozeTime")
    for (node in AppSitemap.nodes) {
      val controls = node.chrome
      assertTrue(controls.isEmpty() == (node.id in exempt) && controls.distinctBy { it.control }.size == controls.size, node.id)
      for (spec in controls) {
        val valid = when (spec.role) {
          ChromeRole.Search -> spec.material == MaterialSpec.GlassSearchBar && spec.motion == MotionSpec.ExpandSearch
          ChromeRole.Close -> spec.material == MaterialSpec.GlassCircle && spec.heightDp == 44 && spec.motion == MotionSpec.Fixed
          ChromeRole.Heading -> spec.material == MaterialSpec.Canvas && spec.anchor == AnchorSpec.Canvas
          ChromeRole.Segments, ChromeRole.Dock -> spec.material == MaterialSpec.GlassCapsule && spec.press == PressSpec.SelectionOnly
          ChromeRole.Composer -> spec.material == MaterialSpec.RefractiveComposer && spec.motion == MotionSpec.ExpandLeft
          ChromeRole.Panel, ChromeRole.Menu, ChromeRole.Picker -> spec.material == MaterialSpec.GlassPanel
          ChromeRole.Header -> spec.material == MaterialSpec.GlassCapsule
          ChromeRole.Action, ChromeRole.NewThread -> spec.material in setOf(MaterialSpec.GlassCircle, MaterialSpec.GlassCapsule)
        }
        assertTrue(valid, "${node.id}: $spec")
      }
    }
  }

  @Test fun tierThreeRefractsAllLenses() {
    val gate = source("GlassSurface").substringAfter("valrefractive=", "").substringBefore("valband=")
    val styles = listOf("Control", "Thumb", "Composer", "Panel", "TitlePanel")
    assertTrue("tier.refractive" in gate && ("style==" !in gate || styles.all { "GlassStyle.$it" in gate }),
      "Tier 3 excludes the composer or panels: ${gate.take(180)}")
  }

  @Test fun panelsHaveTheirOwnShader() {
    assertTrue("PanelShader" in source("GlassLens"), "Missing continuous-corner PanelShader")
  }

  @Test fun composerUsesTheSharedLens() {
    assertTrue(".glassSurface(GlassStyle.Composer," in source("Composer"), "Composer must use the refractive composer lens")
  }

  @Test fun transcriptHasNoScrollCurtain() {
    assertTrue(listOf("ThreadScreen", "ThreadChrome").none { ".threadScrollFade(" in source(it) }, "Transcript still clipped or faded")
  }

  @Test fun transcriptHasNoHeaderGuard() {
    assertTrue(listOf("ThreadScreen", "ThreadChrome").none { "HeaderGuard(" in source(it) }, "Transcript masked by HeaderGuard")
  }

  @Test fun homeRootIsUnmasked() = assertTrue(".rootEdges(" !in source("HomeScreen"), "Home paints rootEdges")
  @Test fun homeDockIsUnmasked() = assertTrue(".dockEdges(" !in source("HomeScreen"), "Home paints dockEdges")

  @Test fun pickerUsesPanelLens() {
    val code = source("ModelPicker").block("funPickerBody(")
    assertTrue(".glassSurface(GlassStyle.Panel," in code && ".background(colors.sheet" !in code, "Picker must replace opaque sheet fill with panel glass")
  }

  @Test fun filesHasOneRecordingOwner() {
    val files = source("FilesScreen").block("funFilesScreen(")
    val root = source("AppRoot")
    assertTrue(!("PageBackdrop{" in root && "FilesScreen(" in root.block("PageBackdrop{") &&
      ("Backdrop(" in files || "LocalGlassBackdropprovides" in files)), "Files re-records the enclosing PageBackdrop")
  }

  @Test fun filesActionsUseGlass() {
    val header = source("FilesScreen").block("funFilesHeader(")
    val tool = source("ToolChrome")
    assertTrue("ToolHeader(" in header && "ToolButton(" in tool.block("funToolHeader(") &&
      ".glassSurface(GlassStyle.Control," in tool.block("funToolButton(") &&
      ".glassSurface(GlassStyle.Control," in header && "Glyphs.Refresh" in header && "Glyphs.Search" in header,
      "Files needs a round Back and glass Refresh/Search capsule")
  }

  private fun search(surface: String, file: String) {
    val component = chrome(surface, "SearchBar").material.name
    val code = source(file)
    assertTrue("$component(" in code && (file != "SettingsIndex" || "Field(field,\"Search settings\"" !in code),
      "$surface must use the shared $component")
  }

  @Test fun filesSearch() = search("Files", "FilesScreen")
  @Test fun settingsSearch() = search("Settings", "SettingsIndex")
  @Test fun chatsSearch() = search("Chats", "ChatsHeader")

  @Test fun findInFileCannotDefaultToSolid() {
    val find = source("FileScreen").block("funFindBar(")
    assertTrue("GlassSearchBar(" in find && "glass=false" !in find, "FindBar uses a plain field, including LineField's implicit glass=false")
  }

  @Test fun searchHasAnIconDismissal() {
    val chats = source("ChatsHeader")
    val bar = production.values.flatten().filter { it.path.startsWith("src/") && "fun GlassSearchBar(" in it.readText() }
      .joinToString { it.code().block("funGlassSearchBar(") }
    assertTrue("\"Cancel\"" !in chats && "Glyphs.Close" in bar && "\"Close search\"" in bar &&
      ("GlassCircle(" in bar || "GlassAction(" in bar || "glassSurface(GlassStyle.Control" in bar),
      "Shared search must dismiss with a round glass X, without text Cancel")
  }

  @Test fun threadChooseUsesTheHeaderAnchor() {
    val code = source("ThreadScreen")
    assertTrue(chrome("ThreadMenu", "MenuStep.Choose").anchor == AnchorSpec.TopRightPopover &&
      Regex("""MenuStep\.Choose.{0,150}AnchoredMenu\(""").containsMatchIn(code) &&
      !Regex("""MenuStep\.Choose.{0,100}RowMenu\(""").containsMatchIn(code),
      "Thread actions still route Choose to a sheet instead of AnchoredMenu")
  }

  private fun tool(surface: String, file: String, entry: String) {
    val control = AppSitemap.nodes.single { it.id == surface }.chrome.single { it.control in setOf("TerminalKeys", "ToolSegments") }
    val code = source(file)
    val root = source("AppRoot")
    val recorded = "$entry(" in root.block("PageBackdrop{") && "Backdrop(" in source("AppBar").block("funPageBackdrop(")
    val call = control.control + "("
    val escaped = listOf("PageBar(", "PageChrome(", "PageOverlay(", "CompositionLocalProvider(LocalGlassBackdropprovides")
      .any { marker -> marker in code && call in code.block(marker) }
    assertTrue(call in code && (!recorded || escaped) && !("Backdrop(" in code && call in code.block("Backdrop(")),
      "$surface: $call is in the recorded page body where LocalGlassBackdrop is null")
  }

  @Test fun changesSegmentsSampleOutsideRecording() = tool("Changes", "ChangesScreen", "ChangesScreen")
  @Test fun terminalKeysSampleOutsideRecording() = tool("Terminal", "TerminalScreen", "TerminalDestination")

  @Test fun changesHeaderIsGlass() {
    val tool = source("ToolChrome").block("funToolHeader(")
    assertTrue("ToolHeader(" in source("ChangesScreen") && "PageBar(" in tool &&
      ("GlassCapsule(" in tool || "glassSurface(GlassStyle.Control" in tool), "Changes header needs a glass capsule outside recording")
  }

  @Test fun workflowFiltersSampleOutsideRecording() {
    val page = source("ReviewHub").block("funReviewBody(")
    val workflow = source("WorkflowRunsScreen")
    assertTrue("ToolSegments(" in workflow.block("filters={") && "filters()" !in page.block("Backdrop(source,") &&
      "filters()" in page.block("CompositionLocalProvider(LocalGlassBackdropprovides") &&
      "glassSurface(GlassStyle.Control" in source("ToolChrome").block("funToolSegments("),
      "Workflow segments must be in the live ReviewPage overlay")
  }

  private fun branding(file: String, pattern: String) {
    val matches = production.getValue(file).flatMap { path ->
      tokens(path.readText()).filter { it.startsWith('"') && Regex(pattern).containsMatchIn(it) }
    }
    assertTrue(matches.isEmpty(), "$file still exposes legacy branding: $matches")
  }

  @Test fun sharedCopyCannotReintroduceLegacyBranding() {
    val legacy = Regex("""Fast closed unexpectedly|while Fast is open|fast-(crash|diagnostics)\.txt""")
    val matches = production.values.flatten().filter { it.path.startsWith("../core/") }.filter { file ->
      val source = file.readText()
      legacy.containsMatchIn(source) && tokens(source).any { it.startsWith('"') && legacy.containsMatchIn(it) }
    }
    assertTrue(matches.isEmpty(), "Legacy client copy in ${matches.map { it.name }}")
  }

  @Test fun crashTitle() = branding("LocalDiagnostics", "Fast closed unexpectedly")
  @Test fun crashFilename() = branding("LocalDiagnostics", """fast-crash\.txt""")
  @Test fun diagnosticHeader() = branding("DiagnosticExport", """^"Fast(\s|")""")
  @Test fun diagnosticFilename() = branding("DiagnosticActions", """fast-diagnostics\.txt""")
  @Test fun labsHeading() = branding("LabsScreen", """^"Fast"$""")
  @Test fun notificationCopy() = branding("SettingsScreen", "while Fast is open")
  @Test fun labsSearchKeywords() = branding("SettingsIndex", """(?i)\bfast inbox\b""")

  @Test fun noUniversalPressShrink() {
    val draw = source("FastPressFeedback").block("funContentDrawScope.draw(")
    assertTrue(!Regex("""(?:1f-0?\.04f\*\w+|0?\.96f)""").containsMatchIn(draw), "All controls still shrink by 4%")
  }

  @Test fun usageHasNoSecondIndication() = assertTrue("FastPressFeedback.Circle" !in source("UsageControls"), "Usage paints a Circle press")
  @Test fun toolSegmentsHaveNoSecondIndication() = assertTrue("FastPressFeedback.Circle" !in source("ToolChrome").block("funToolSegments("), "ToolSegments paints a Circle press")
  @Test fun dockHasNoSecondIndication() = assertTrue("FastPressFeedback.Dock" !in source("BottomNav"), "Dock paints a second press layer")

  private fun compact(control: String) {
    val body = source("UsageControls").block("fun$control(")
    val height = chrome("Usage", control).heightDp
    assertTrue("$height.dp" in body && ("glassSurface(" in body || "GlassCapsule(" in body), "$control must use a ${height}dp glass pill")
  }

  @Test fun usagePill() = compact("UsageMetrics")
  @Test fun periodPill() = compact("Periods")

  private val heading get() = source("Headings").block("funGroupHeading(")
  @Test fun headingIsOnCanvas() = assertTrue(".groupRow(" !in heading, "Heading shares the thread card")
  @Test fun headingHasNoPaintedPress() = assertTrue(".tap(" !in heading && "FastPressFeedback.Row" !in heading, "Heading paints a row highlight")
  @Test fun noGeneratedInitial() {
    assertTrue("ProjectChip(" !in heading && !("GroupIcon(name,icon)" in heading &&
      "name.take(1)" in source("ChatMenus").block("funGroupIcon(")), "Group without an icon gets an initial tile")
  }

  @Test fun detailsRevealDownFromTitle() {
    val frame = source("ThreadDetailsPanel")
    assertTrue(chrome("ThreadDetails", "ThreadDetailsPanel").motion == MotionSpec.RevealDown &&
      "FastSheet(" !in frame && "scaleY=scaleX" !in frame &&
      ("PullDownPanel(" in frame || "clipRect(" in frame || "expandVertically(" in frame), "Title panel zooms instead of revealing its lower edge")
  }

  @Test fun detailsHaveNoOutline() = assertTrue(".border(" !in source("ThreadDetailsPanel"), "Unexpected details outline")
  @Test fun sideChatIsBorderless() = assertTrue(".border(" !in source("ConversationTools").block("funSideChatSheet("), "Side chat has an explicit border")
  @Test fun screenshotsAreNotCroppedToBlankCenters() = assertTrue("ContentScale.Crop" !in source("ImageViews").block("funImageThumb("), "Portrait attachments lose their top and bottom")
  @Test fun previewUsesProductionDetails() {
    val preview = File("src/debug/kotlin").walkTopDown().single { it.name == "WaveBPreviews.kt" }.code()
    assertTrue("SampleDetails(" !in preview && "ThreadDetailsPanel(" in preview, "Preview substitutes CPU-only SampleDetails")
  }
}
