package dev.deepu.fast.app.debug

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import dev.deepu.fast.app.images.LocalPictures
import dev.deepu.fast.app.images.Pictures
import dev.deepu.fast.app.R
import androidx.compose.ui.platform.LocalDensity
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.actions.MenuStep
import dev.deepu.fast.app.changes.ChangesScreen
import dev.deepu.fast.app.files.FilesScreen
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.sidechat.SideChatSheet
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.changes.ChangeScope
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.background
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import dev.deepu.fast.app.images.ImageTray
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.attach.HeldImages
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.details.*
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.picker.*
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.thread.*
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.OptionValue
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.picker.RunSettings
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.UserMessageRow

@Composable
internal fun LivePreview(
  state: String, dark: Boolean, glass: Boolean, exit: () -> Unit,
  core: T3Core = (LocalContext.current.applicationContext as FastApp).core,
) {
  val hosts by core.environments.collectAsState()
  val host = hosts.singleOrNull { it.id.value == "fake-env" } ?: return
  val shell by (core.shell(host.id) ?: return).collectAsState()
  val session = shell.confirmedSession ?: return
  val usage = state == "b5_usage_compact"
  FastDesign.Theme(if (usage) FastSurface.Usage else FastSurface.Thread, dark) {
    WindowGlassHost(glass, Modifier.background(Fast.colors.screen)) {
      key(state, session) {
        val thread = when (state) {
          "b5_thread_working" -> "thread-5"
          "b6_thread_status_guard", "b5_thread_clean_glass" -> "thread-1"
          else -> "thread-3"
        }
        val ref = remember { ThreadRef(host.id, ThreadId(thread)) }
        when (state) {
          "b5_files_glass", "b5_changes_glass" -> {
            val workspace = visibleTools(core, ref, session).tools?.workspace(ref.threadId)
            if (workspace != null) PageBackdrop {
              if (state == "b5_files_glass") {
                FilesScreen(core, Route.Files("files", workspace, "App", "main"), {}, {}, {}, exit)
              } else ChangesScreen(core, workspace, ChangeScope.Uncommitted, exit, {})
            }
          }
          "b5_usage_compact" -> CompactUsage(session)
          "b5_thread_working" -> ThreadScreen(core, remember { WarmHandles(core) }, Route.Thread("thread", ref),
            remember { mutableIntStateOf(0) }, null, {}, exit, exit, {}, {})
          "b6_picker_with_images" -> {
            val context = LocalContext.current
            val pictures = remember(core, context) {
              Pictures(core, null, context, 512 * 1024).apply {
                listOf(R.drawable.terce_flat, R.drawable.terce_mark).forEachIndexed { index, icon ->
                  rename("local/shot-$index", checkNotNull(context.getDrawable(icon)).toBitmap(96, 96).asImageBitmap())
                }
              }
            }
            CompositionLocalProvider(LocalPictures provides pictures) { LiveThread(core, ref, state, exit) }
          }
          else -> LiveThread(core, ref, state, exit)
        }
      }
    }
  }
}

@Composable
private fun LiveThread(core: T3Core, ref: ThreadRef, state: String, exit: () -> Unit) {
  val handle = remember(core, ref) { core.thread(ref) }
  DisposableEffect(handle) { onDispose { handle.close() } }
  val model by handle.model.collectAsState()
  if (model.confirmedSession == null) return
  val anchors = remember { HeaderAnchors() }
  val control = rememberLiveModelControl(core, handle)
  val field = rememberTextFieldState(if (state == "b5_composer_multiline_right")
    "Check the upload flow.\nResume after a disconnect.\nVerify each checksum.\nReport any retries." else "")
  var details by remember { mutableStateOf(state == "12_thread_details" || state == "b5_thread_details_live") }
  var menu by remember { mutableStateOf(MenuStep.Choose.takeIf { state == "b5_thread_more_popover" }) }
  var picker by remember { mutableStateOf(state == "b5_picker_3_models" || state.startsWith("b6_picker_")) }
  val images = remember {
    if (state == "b6_picker_with_images") HeldImages(List(2) {
      LocalImage("shot-$it", "Screen ${it + 1}", "image/png", 2048, 320, 480, "", "")
    }, 0) else HeldImages.NONE
  }
  var side by remember { mutableStateOf(state == "b5_side_chat") }
  val progress = { if (details) 1f else 0f }
  val close = { details = false; menu = null }
  val transcript = rememberTranscriptHandle()
  val actions = remember(handle) {
    TranscriptActions({}, {}, handle::loadOlder, handle::retry, handle::discard, handle::viewport,
      ref.environmentId, { Modifier }, { AuthorLine("", null) }, thread = ref)
  }
  if (state == "b5_thread_clean_glass" || state == "b6_thread_status_guard") {
    val density = LocalDensity.current
    LaunchedEffect(transcript) {
      snapshotFlow { transcript.list.layoutInfo.totalItemsCount }.first { it > 12 }
      transcript.list.scrollToItem(transcript.list.layoutInfo.totalItemsCount / 2, with(density) { 96.dp.roundToPx() })
    }
  }
  ProvideTicker(60000, running = false) {
    ThreadChrome(
      detailsProgress = progress,
      top = {
        ThreadHeaderBar(model.header.title, null, progress, details, exit,
          { menu = null; details = !details }, { details = false; menu = MenuStep.Choose }, anchors = anchors)
      },
      bottom = {
        if (images.images.isNotEmpty() && picker) {
          val layer = LocalPickerLayer.current
          SideEffect { layer?.foldAttachments = true }
        }
        Composer(field, remember { mutableIntStateOf(0) }, model.composer, model.composer.offer, {},
          Modifier.navigationBarsPadding(), images = images, liveModel = control, onAttach = {})
      },
      content = { top, bottom ->
        Backdrop(LocalGlassBackdrop.current) {
          Transcript(model.rows, model.older, emptySet(), actions, transcript, Modifier.fillMaxSize(),
            core = core, topInset = top, bottomInset = bottom)
        }
      },
      panels = {
        if (details) ThreadDetailsPanel(core, ref, model, {}, {}, close, onTerminal = {}, onGit = {},
          onHost = {}, onModel = {}, onUsage = {}, onGroup = {}, anchorBottom = anchors.title)
        if (menu != null) ThreadTools(core, ref, model, menu, false, progress, anchors, Modifier, null,
          sideChats = {}, onFiles = close, onTerminal = { close() }, onChanges = { close() }, onTool = { close() },
          onAgents = close, onHost = close, onModel = close, onUsage = close, onMenu = { menu = it }, onLeave = exit, onClose = close)
      },
      dialogs = {
        if (picker) PickerWindow(false, { picker = false }, {}) {
          SamplePicker(state == "b6_picker_sliders" || state == "b5_picker_3_models", threeModels = true)
        }
        if (side) SideChatSheet({ side = false }, { side = false })
      },
    )
  }
}

@Composable
fun WaveBPreview(state: String, dark: Boolean, glass: Boolean) {
  val number = when (state) {
    "08_thread_messages" -> 8
    "09_thread_approval" -> 9
    "10_thread_question" -> 10
    "11_thread_multi_q" -> 11
    "13_model_picker" -> 13
    "picker_multiline_attachments" -> 15
    "picker_options_inline" -> 16
    "composer_multiline" -> 17
    "14_thread_bg_work" -> 14
    else -> error("Unknown Wave B preview")
  }
  FastDesign.Theme(FastSurface.Thread, dark) {
    CompositionLocalProvider(LocalGlass provides rememberGlassEnvironment(glass)) {
      key(state, dark, glass) { SampleThread(number) }
    }
  }
}

@Composable
private fun SampleThread(number: Int) {
  val colors = Fast.colors
  val title = when (number) {
    9, 13 -> "Resume interrupted uploads"
    10 -> "Billing API main"
    11 -> "Performance-first app rebuild"
    14 -> "Ingest worker in Rust"
    else -> "Offline sync for the mobile app"
  }
  val status = when (number) {
    9, 13 -> "Approval needed"
    10, 14 -> "Working · 38s"
    11 -> "Question"
    else -> null
  }
  var picking by remember { mutableStateOf(number == 13 || number == 15 || number == 16) }
  ThreadChrome(
    top = { ThreadHeaderBar(title, status, { 0f }, false, {}, {}, {}) },
    bottom = {
      Column(Modifier.navigationBarsPadding().padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
        if (number == 14) Row(Modifier.height(44.dp).padding(start = 10.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
          WorkingSpinner()
          Txt("Tests · 3 subagents", Fast.type.meta, colors.glassMuted)
          Icon(Glyphs.ChevronUp, colors.glassMuted, 14.dp)
        }
        if (number in 9..11 || number in 13..14) SampleRequest(if (number == 13) 9 else number)
        Spacer(Modifier.height(8.dp))
        if (number == 15 || number == 17) SampleDraft(number == 15)
        else SampleComposer(number)
      }
    },
    content = { top, bottom ->
      Backdrop(LocalGlassBackdrop.current) {
        SampleFeed(number, PaddingValues(start = 18.dp, end = 18.dp, top = top + 12.dp, bottom = bottom + 8.dp))
      }
    },
    dialogs = {
      if (picking) PickerWindow(false, { picking = false }, {}) { SamplePicker(number == 16) }
    },
  )
}

@Composable
private fun SampleFeed(number: Int, insets: PaddingValues) {
  val colors = Fast.colors
  val actions = remember { TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("sample"), { Modifier }, { AuthorLine("", null) }) }
  val base = Fast.theme
  val theme = remember(base) { base.replyTheme() }
  @Composable
  fun bubble(text: String) {
    val row = remember(text) { UserMessageRow("sample", null, MessageId("sample"), text, emptyList(), 0, Delivery.Sent) }
    SentBubble(row, false, actions)
  }
  @Composable
  fun prose(text: String) {
    CompositionLocalProvider(LocalFastTheme provides theme) {
      MarkdownBlocks(remember(text) { MarkdownParser.parse(text) }, theme.assistantMd, Modifier.padding(bottom = 8.dp))
    }
  }
  val short = number == 10 || number == 11 || number == 14
  LazyColumn(Modifier.fillMaxSize(), contentPadding = insets, reverseLayout = !short) {
    item(key = "conversation", contentType = "sample") {
      Column {
        when (number) {
          10 -> {
            bubble("How often do we retry a failed payment?")
            prose("The delay doubles after each attempt. A long outage can leave a payment waiting several minutes, even after the provider recovers.")
            bubble("Cap the delay and test what happens when Stripe comes back online.")
          }
          11 -> {
            bubble("Can we fit more threads on a phone without shrinking the text?")
            prose("Yes. The title and project can share the first two lines. Keeping the latest message adds a third line to each thread.")
            bubble("Let’s try the denser list first. Which screens would change?")
          }
          14 -> {
            bubble("If we stop the worker halfway through a batch, what happens on restart?")
            prose("The worker restarts from the previous checkpoint. That can replay rows already written before the interruption.")
            bubble("Check for duplicate writes and compare throughput.")
          }
          else -> {
            bubble("Keep uploads safe if the app closes.")
            prose("I moved it to disk and made uploads resumable:\n\n- **Write-ahead file:** each item is saved before it starts uploading.\n- **Resume on launch:** unfinished items restart from the last confirmed chunk.\n- **No duplicates:** the server dedupes by upload id.")
            Row(Modifier.padding(bottom = 8.dp).background(colors.secondary, RoundedCornerShape(12.dp)).height(44.dp)
              .padding(horizontal = 11.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
              Icon(DocumentGlyph, colors.foreground, 18.dp)
              Txt("SyncQueue.kt", Fast.type.footnoteMono, colors.foreground)
            }
            prose("~~~kotlin\nval pending = queue.load()\npending.forEach {\n    upload.resume(it.id, it.offset)\n}\n~~~\n\nI killed the app 20 times mid-upload. Every file arrived once.")
            if (number == 8) Row(Modifier.fillMaxWidth().height(48.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
              Icon(DocumentGlyph, colors.iconMuted, 17.dp)
              Txt("4 files changed", Fast.type.meta, colors.foregroundMuted)
              Txt("+42", Fast.type.meta, colors.statusDone)
              Txt("−9", Fast.type.meta, colors.dangerForeground)
              Icon(Glyphs.ChevronRight, colors.iconMuted, 16.dp)
              Spacer(Modifier.weight(1f))
              TranscriptOverflow("Changed file actions", "4 files changed  +42  −9", "changes.txt")
            }
            bubble("Nice. Add a test for it and open a PR.")
            if (number == 8) Row(Modifier.fillMaxWidth().height(56.dp)
              .background(colors.choice, RoundedCornerShape(18.dp)).padding(horizontal = 14.dp),
              Arrangement.SpaceBetween, Alignment.CenterVertically) {
              Txt("Message from Alex", Fast.type.meta, colors.foreground)
              Txt("Review", Fast.type.meta, colors.primaryText)
            }
          }
        }
      }
    }
  }
}

@Composable
private fun SampleRequest(number: Int) {
  val colors = Fast.colors
  val background = number == 14
  val approval = background || number == 9
  val optional = number == 10
  val title = when (number) {
    9 -> "Run this command?"
    10 -> "Optional question"
    11 -> "Question 1 of 2"
    else -> "Test worker restarts"
  }
  var step by remember { mutableIntStateOf(0) }
  val prompts = listOf("Which row layout should I build first?", "Which row layout should I build next?")
  val answers = remember { mutableStateListOf(-1, -1) }
  val answer = answers[step]
  var collapsed by remember { mutableStateOf(false) }
  Column(Modifier.fillMaxWidth().heightIn(max = 390.dp).glassSurface(GlassStyle.Panel, 24.dp).padding(horizontal = 8.dp)) {
    RequestHeader(if (number == 11) "Question ${step + 1} of 2" else title, 0, if (background) 2 else if (approval) 3 else 1, collapsed, { collapsed = !collapsed }, {}, number == 9)
    if (!collapsed) {
      Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState()).padding(horizontal = 10.dp)) {
        if (approval) {
          if (background) Txt("Read outside the workspace?", Fast.type.bodyMedium.copy(fontSize = 18.sp), colors.foreground)
          Txt(if (background) "Check how Tokio stops an in-progress write." else "Check that uploads resume after the app closes.",
            Fast.type.body, colors.glassMuted, Modifier.padding(vertical = 7.dp))
          ApprovalEvidence(if (background) "~/.cargo/registry/src/index.crates.io-6f17d22bba15001f/tokio-1.42.0/src/runtime/task/harness.rs"
            else "./gradlew :app:testDebugUnitTest --tests SyncQueueTest", false)
        } else {
          Txt(if (optional) "Cap retries at 30 or 60 seconds?" else prompts[step],
            Fast.type.bodyMedium.copy(fontSize = 18.sp), colors.foreground, Modifier.padding(bottom = 6.dp))
          AnswerOption(if (optional) "30 seconds" else "Compact", if (optional) "Gives up sooner, fewer stuck jobs" else "Two lines per thread, about 12 on screen", false, answer == 0, true) { answers[step] = 0 }
          RequestDivider()
          AnswerOption(if (optional) "60 seconds" else "Comfortable", if (optional) "Gentler on the payment provider" else "Adds the last message, about 8 on screen", false, answer == 1, true) { answers[step] = 1 }
          RequestDivider()
          AnswerOption("Other", "Write your own answer", false, answer == 2, true) { answers[step] = 2 }
        }
      }
      RequestActions {
        if (optional || approval) RequestButton(if (approval) "Decline" else "Dismiss", false) {}
        Spacer(Modifier.weight(1f))
        if (approval) ApprovalConfirm(true, true, {}, {})
        else {
          if (!optional) QuestionOverflow(prompts, step) { step = it }
          RequestButton(if (optional || step == 1) "Send answer" else "Next", true, answer >= 0) {
            if (!optional && step == 0) step++
          }
        }
      }
    }
  }
}

@Composable
private fun SampleDraft(attachments: Boolean) {
  val field = rememberTextFieldState("Check the upload flow.\nResume after a disconnect.\nKeep the original filename.\nVerify each checksum.\nReport any retries.")
  val colors = Fast.colors
  Column(Modifier.fillMaxWidth().composerAnchor()) {
    if (attachments) {
      val files = remember { listOf("log", "spec", "test").map {
        LocalImage(it, "$it.txt", "text/plain", 2800, 0, 0, "", "")
      } }
      ImageTray(files, 0, {}, Modifier.padding(bottom = 8.dp))
    }
    ComposerRow(field, attachments, Modifier.fillMaxWidth().glassSurface(GlassStyle.Composer, 28.dp).padding(vertical = 2.dp)) { _, measured ->
      IconButton(Glyphs.Plus, "Attach", {}, Modifier.size(48.dp))
      BasicTextField(field, Modifier.padding(vertical = 10.dp), textStyle = Fast.theme.composerTextStyle, onTextLayout = { measured(it) })
      Row(Modifier.height(48.dp), verticalAlignment = Alignment.CenterVertically) {
        ModelMark("claude", UsageModes(false, false))
        Txt("Opus 5.5", Fast.type.footnoteMedium, colors.foreground)
      }
      Box(Modifier.size(48.dp).padding(5.dp).background(colors.foreground, CircleShape), contentAlignment = Alignment.Center) {
        Icon(Glyphs.ArrowUp, colors.screen, 21.dp)
      }
    }
  }
}

@Composable
private fun SampleComposer(number: Int) {
  val colors = Fast.colors
  val running = number == 10 || number == 14
  val hint = when (number) {
    9, 13 -> "Decline & reply"
    10, 14 -> "Send a follow-up"
    11 -> "Skip & reply"
    else -> "Ask anything"
  }
  Row(Modifier.fillMaxWidth().composerAnchor().height(52.dp).glassSurface(GlassStyle.Composer, 28.dp).padding(horizontal = 8.dp),
    Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
    Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) { Icon(Glyphs.Plus, colors.foreground, 22.dp) }
    Txt(hint, Fast.type.body, colors.glassMuted, Modifier.weight(1f), maxLines = 1)
    Row(if (number == 13) Modifier.background(colors.choice, CircleShape).padding(horizontal = 8.dp, vertical = 10.dp) else Modifier,
      verticalAlignment = Alignment.CenterVertically) {
      ModelMark(if (number == 10) "codex" else "claude", UsageModes(false, false))
      if (number == 13) Txt("Opus 5.5", Fast.type.footnoteMedium, colors.foreground)
    }
    Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) { Icon(Microphone, colors.foreground, 19.dp) }
    if (running) Box(Modifier.size(36.dp).background(colors.foreground, CircleShape), contentAlignment = Alignment.Center) {
      Icon(Glyphs.Stop, colors.screen, 16.dp)
    }
  }
}

@Composable
internal fun SamplePicker(optionsOpen: Boolean, threeModels: Boolean = false) {
  val providers = remember {
    val options = listOf(
      OptionDescriptor("effort", "Effort", OptionType.Select, "reasoning", OptionValue.Text("high"),
        listOf("Low", "Medium", "High", "Max").map { OptionChoice(it.lowercase(), it, it == "High") }),
      OptionDescriptor("fastMode", "Fast mode", OptionType.Boolean, null, null, emptyList()),
      OptionDescriptor("extendedContext", "Extended context", OptionType.Boolean, null, null, emptyList()),
      OptionDescriptor("ultracode", "Ultracode", OptionType.Boolean, null, null, emptyList()),
    )
    listOf("claude" to "Opus 5.5", "codex" to "GPT-6.3 Astra", "cursor" to "Composer 2", "grok" to "Grok",
      "opencode" to "Kimi K3", "antigravity" to "Gemini").mapIndexed { index, (driver, name) ->
      val model = ModelFacts(name, name, null, null, index < 2, false, false, descriptors = if (index == 0) options else emptyList())
      ProviderFacts(driver, driver, if (driver == "opencode") "OpenCode" else driver.replaceFirstChar { it.uppercase() }, true, true, null, emptyList(), true, listOf(model))
    }
  }
  var favorites by remember { mutableStateOf(providers.filterIndexed { i, _ -> i < 3 || !threeModels && i == 4 }
    .map { ModelFavorite(it.instanceId, it.models.first().slug) }.toSet()) }
  var target by remember { mutableStateOf(RunSettings(ModelPick("claude", "Opus 5.5"), RuntimeMode.ApprovalRequired)) }
  PickerBody(providers, favorites, target, listOf(RuntimeMode.ApprovalRequired, RuntimeMode.FullAccess), null, true,
    { target = it }, { model, add -> favorites = if (add) favorites + model else favorites - model }, {}, {}, initialOptions = optionsOpen)
}
