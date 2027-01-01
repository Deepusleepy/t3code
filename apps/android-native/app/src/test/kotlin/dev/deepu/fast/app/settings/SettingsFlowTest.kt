package dev.deepu.fast.app.settings

import dev.deepu.fast.app.theme.AppearancePrefs
import dev.deepu.fast.app.theme.AppearanceState
import dev.deepu.fast.app.theme.TextSize
import dev.deepu.fast.app.theme.DevicePreferences
import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.provider.Settings
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import android.view.WindowInsetsController
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.ActivityOptionsCompat
import dev.deepu.fast.app.design.FastSurface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.runtime.mutableIntStateOf
import dev.deepu.fast.app.palette.TabLayout
import dev.deepu.fast.app.palette.TabDestination
import dev.deepu.fast.core.present.FollowUp
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.notify.NotificationMode
import dev.deepu.fast.app.notify.NotificationPrefs
import dev.deepu.fast.app.theme.FontChoice
import dev.deepu.fast.app.theme.ThemeMode
import dev.deepu.fast.app.theme.ThemePalette
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.runtime.ForgetResult
import dev.deepu.fast.core.runtime.T3Core
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.coroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsFlowTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  @get:Rule val app = AppRig(compose)

  private fun row(text: String): SemanticsNodeInteraction {
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
    return compose.onNode(hasText(text))
  }

  @Test
  @Config(qualifiers = "night")
  fun bothSystemBarsFollowAppearanceAcrossSettingsHomeAndUsage() {
    app.pair()
    val controller = checkNotNull(compose.activity.window.insetsController)
    val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
    fun assertLightStatusBar(expected: Boolean) = compose.runOnIdle {
      val screen = FastSurface.Chats.canvas(!expected)
      assertEquals(screen.toArgb(), (compose.activity.window.decorView.background as ColorDrawable).color)
      assertEquals(expected, controller.systemBarsAppearance and light != 0)
      assertEquals(expected, controller.systemBarsAppearance and WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS != 0)
    }
    controller.setSystemBarsAppearance(0, light)
    app.show(dark = true)
    compose.onNode(hasContentDescription("Settings")).performClick()
    app.waitFor("System")
    row("Appearance").performClick()
    row("Light").performClick()
    assertLightStatusBar(true)
    row("Dark").performClick()
    assertLightStatusBar(false)
    row("Light").performClick()
    compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    row("Appearance").assertTextContains("Light")
    assertLightStatusBar(true)
    compose.onNode(hasContentDescription("Settings sections")).performClick()
    compose.onNode(hasText("Back")).performClick()
    compose.onNode(hasContentDescription("Settings")).assertExists()
    assertLightStatusBar(true)
    compose.onNode(hasContentDescription("Usage")).performClick()
    app.waitFor("Usage")
    assertLightStatusBar(true)
  }

  @Test
  @Config(qualifiers = "w400dp-h1000dp")
  fun coldSettingsOpenShowsDefaultsWhilePreferencesLoadOffMain() {
    app.pair()
    compose.activity.getSharedPreferences("appearance", 0).edit().putString("mode", "Dark").commit()
    NotificationPrefs(compose.activity).setMode(NotificationMode.All)
    val reads = ConcurrentLinkedQueue<String>()
    val release = CountDownLatch(1)
    val context = object : ContextWrapper(compose.activity) {
      override fun getApplicationContext() = this
      override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val store = super.getSharedPreferences(name, mode)
        if (name != "appearance" && name != "notifications") return store
        return object : SharedPreferences by store {
          override fun getAll(): Map<String, *> {
            check(!Looper.getMainLooper().isCurrentThread) { "Read $name on the UI thread" }
            reads.add(name)
            release.await()
            return store.all
          }
        }
      }
    }
    try {
      compose.setContent {
        CompositionLocalProvider(LocalContext provides context) {
          SettingsScreen(app.core, {}, {}, {}, {})
        }
      }
      compose.onNode(hasText("Settings")).assertIsDisplayed()
      compose.onNode(hasText("Appearance")).assertTextContains("System")
      compose.onNode(hasText("All")).assertDoesNotExist()
    } finally {
      release.countDown()
    }
    app.waitFor("Dark")
    row("Appearance").assertTextContains("Dark").performClick()
    row("Light").performClick().assertIsSelected()
    compose.onNode(hasContentDescription("Back")).performClick()
    row("Notifications").performClick()
    row("All").assertIsSelected()
    row("Off").performClick().assertIsSelected()
    assertEquals(ThemeMode.Light, DevicePreferences.get(context).appearance.state.value.mode)
    assertEquals(NotificationMode.Off, NotificationPrefs(compose.activity).mode.value)
    assertEquals(listOf("appearance", "notifications"), reads.sorted())
  }

  @Test
  @Config(qualifiers = "w320dp-h640dp")
  fun appearanceUpdatesThePreviewAndBackReturnsToSettingsWithTheSavedChoices() {
    app.pair()
    app.show()
    compose.onNode(hasContentDescription("Settings")).performClick()
    app.waitFor("System")
    compose.onNode(hasText("Environments")).assertExists()
    row("Appearance").assertHeightIsAtLeast(48.dp).performClick()
    compose.onNode(hasText("System")).assertIsSelected()
    row("Dark").performClick().assertIsSelected()
    row("T3 Chat").assertExists()
    row("Material You").assertExists()
    row("Iris").performClick().assertIsSelected()
    row("System Sans").performClick().assertIsSelected()
    row("Large").performClick().assertIsSelected()
    val preview = row("Ready for review").assertIsDisplayed().fetchSemanticsNode()
    val layouts = mutableListOf<TextLayoutResult>()
    preview.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
    val style = layouts.single().layoutInput.style
    assertEquals(FontFamily.SansSerif, style.fontFamily)
    assertEquals(18.sp, style.fontSize)
    compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    row("Appearance").assertTextContains("Dark").performClick()
    row("Iris").assertIsSelected()
    compose.onNode(hasContentDescription("Back")).performClick()
    row("About").performClick()
    row("Open source licenses").performClick()
    app.waitFor("T3 Code")
    assertEquals(
      AppearanceState(ThemeMode.Dark, ThemePalette.Iris, FontChoice.System, TextSize.Large),
      DevicePreferences.get(compose.activity).appearance.state.value,
    )
  }

  @Test
  fun notificationChoicesPersistIndependentlyOfPermissionAndRefreshAfterGrant() {
    app.pair()
    val prefs = NotificationPrefs(compose.activity)
    var requests = 0
    val refusing = object : ActivityResultRegistryOwner {
      override val activityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
          requests++
          dispatchResult(requestCode, false)
        }
      }
    }
    compose.setContent {
      CompositionLocalProvider(LocalActivityResultRegistryOwner provides refusing) {
        SettingsScreen(app.core, {}, {}, {}, {}, notificationPrefs = prefs)
      }
    }
    row("Notifications").performClick()
    compose.onNode(hasText("Remote push is coming in Beta 2", substring = true)).assertExists()
    row("Off").assertIsSelected()
    compose.onNode(hasText("Allow notifications")).assertDoesNotExist()
    row("Needs attention only").assertHeightIsAtLeast(48.dp).performClick().assertIsSelected()
    assertEquals(NotificationMode.NeedsAttentionOnly, prefs.mode.value)
    assertEquals(0, requests)
    row("Allow notifications").performClick()
    assertEquals(1, requests)
    assertEquals(NotificationMode.NeedsAttentionOnly, NotificationPrefs(compose.activity).mode.value)
    row("Open Android settings").assertHeightIsAtLeast(48.dp).performClick()
    val intent = shadowOf(compose.activity).nextStartedActivity
    assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
    assertEquals(compose.activity.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    compose.onNode(hasText("Notifications are blocked", substring = true)).assertExists()
    row("All").performClick().assertIsSelected()
    assertEquals(NotificationMode.All, NotificationPrefs(compose.activity).mode.value)
    compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
    shadowOf(compose.activity.application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    row("Android permission granted").assertExists()
    compose.onNode(hasText("Open Android settings")).assertDoesNotExist()
    row("All").assertIsSelected()
    compose.onNode(hasText("Allow notifications")).assertDoesNotExist()
    row("Off").performClick().assertIsSelected()
    assertEquals(NotificationMode.Off, NotificationPrefs(compose.activity).mode.value)
  }

  @Test
  @Config(sdk = [30], qualifiers = "w400dp-h1000dp")
  fun androidElevenDoesNotOfferDynamicColorsOrRuntimeNotificationPermission() {
    app.pair()
    shadowOf(compose.activity.getSystemService(NotificationManager::class.java)!!).setNotificationsEnabled(false)
    compose.setContent { SettingsScreen(app.core, {}, {}, {}, {}) }
    app.waitFor("System")
    row("Notifications").performClick()
    row("All").performClick()
    compose.onNode(hasText("Allow notifications")).assertDoesNotExist()
    row("Open Android settings").assertHeightIsAtLeast(48.dp)
    compose.onNode(hasContentDescription("Back")).performClick()
    row("Appearance").performClick()
    row("Ocean").assertExists()
    compose.onNode(hasText("Material You")).assertDoesNotExist()
  }

  @Test
  fun missingNotificationSettingsFallsBackToThisAppsDetails() {
    val context = object : ContextWrapper(compose.activity) {
      override fun startActivity(intent: Intent) {
        if (intent.action == Settings.ACTION_APP_NOTIFICATION_SETTINGS) throw ActivityNotFoundException()
        super.startActivity(intent)
      }
    }
    openNotificationSettings(context)
    val intent = shadowOf(compose.activity).nextStartedActivity
    assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
    assertEquals("package:${context.packageName}", intent.dataString)
  }

  @Test
  fun invalidAppearanceFieldsFallBackIndividually() = runBlocking {
    val context = compose.activity
    val prefs = coroutineScope { AppearancePrefs(context, this) }
    assertEquals(AppearanceState(), prefs.state.value)
    val custom = AppearanceState(ThemeMode.Light, ThemePalette.Grove, FontChoice.System, TextSize.Compact)
    coroutineScope { AppearancePrefs(context, this).update { custom } }
    assertEquals(custom, coroutineScope { AppearancePrefs(context, this) }.state.value)
    context.getSharedPreferences("appearance", Context.MODE_PRIVATE).edit()
      .putInt("mode", 2).putString("palette", "removed").putBoolean("size", true).apply()
    assertEquals(AppearanceState(font = FontChoice.System), coroutineScope { AppearancePrefs(context, this) }.state.value)
  }

  @Test
  fun aNicknameSavedInSettingsNamesTheHostOnItsThreadRowsToo() {
    app.pair()
    app.show()
    app.waitFor { app.shows(FakeWorld.LABEL, substring = true) }
    compose.onNode(hasContentDescription("Settings")).performClick()
    row("Environments").performClick()
    app.waitFor { app.shows("Connected", substring = true) }
    compose.onNode(hasText(FakeWorld.LABEL)).performClick()
    compose.onAllNodes(hasSetTextAction())[0].performTextInput("Desk")
    compose.onNode(hasText("Save")).performClick()
    app.waitFor { app.core.environments.value.single().label == "Desk" }
    compose.onNode(hasText("Use computer's name")).assertExists()
    compose.onAllNodes(hasContentDescription("Back"))[0].performClick()
    app.waitFor("Connect a computer")
    compose.onAllNodes(hasContentDescription("Back"))[0].performClick()
    compose.onNodeWithContentDescription("Settings sections").performClick()
    compose.onNodeWithText("Back").performClick()
    app.waitFor { app.shows("Desk", substring = true) && !app.shows(FakeWorld.LABEL, substring = true) }
  }

  @Test
  fun pairedComputerOpensAndDismissesItsPeerLinks() {
    app.pair()
    app.show()
    compose.onNodeWithContentDescription("Settings").performClick()
    row("Environments").performClick()
    app.waitFor(FakeWorld.LABEL)
    compose.onNodeWithText(FakeWorld.LABEL).performClick()
    row("Linked computers").performClick()
    app.waitFor("Linked computers")
    compose.onNodeWithContentDescription("Back").performClick()
    row("Linked computers").assertIsDisplayed()
  }

  @Test
  @Config(qualifiers = "w360dp-h800dp-xhdpi")
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun forgettingTheOnlyHostTakesItOffThisPhone() {
    app.pair()
    app.show()
    compose.onNode(hasContentDescription("Settings")).performClick()
    row("Environments").performClick()
    app.waitFor(FakeWorld.LABEL)
    compose.onNode(hasText(FakeWorld.LABEL)).performClick()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Remove computer"))
    compose.onNode(hasText("Remove computer")).performClick()
    compose.onNode(hasText("Confirm removal")).assertIsDisplayed().performClick()
    app.waitFor { app.shows("No computers yet", substring = true) }
    assertEquals(emptyList<Any>(), app.core.environments.value)
  }

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun aForgetThatFailsSaysSoAndItsLeftoversAreFinishedWithoutForgettingAgain() {
    val results = ArrayDeque(listOf(ForgetResult.Failed, ForgetResult.Unfinished))
    val finishes = ArrayDeque(listOf(false, true))
    app.pair()
    val real = app.core
    val core =
      object : T3Core by real {
        override suspend fun forget(environment: EnvironmentId): ForgetResult {
          val result = results.removeFirstOrNull() ?: error("forgotten again")
          if (result != ForgetResult.Failed) real.forget(environment)
          return result
        }

        override suspend fun finishForgetting() = finishes.removeFirst()
      }
    app.show(core = core)
    compose.onNode(hasContentDescription("Settings")).performClick()
    row("Environments").performClick()
    app.waitFor(FakeWorld.LABEL)
    compose.onNode(hasText(FakeWorld.LABEL)).performClick()
    val forget = {
      compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Remove computer"))
      compose.onNode(hasText("Remove computer")).performClick()
      compose.onNode(hasText("Confirm removal")).assertIsDisplayed().performClick()
    }
    forget()
    app.waitFor { app.shows("could not be removed", substring = true) }
    forget()
    app.waitFor("Try again now")
    compose.onNode(hasText("Try again now")).performClick()
    app.waitFor { finishes.size == 1 && app.shows("Try again now") }
    compose.onNode(hasText("Try again now")).performClick()
    app.waitFor { app.shows("No computers yet", substring = true) }
  }

  @Test
  fun theLicensesListEveryShippedLibraryWithItsLicenseText() {
    val all = Licenses.from(compose.activity.assets)
    assertEquals("T3 Code", all.first().name)
    assertTrue(all.first().text.orEmpty().startsWith("MIT License"))
    val ui = all.single { it.name == "androidx.compose.ui:ui-android" }
    assertTrue(ui.licenses.contains("Apache"))
    assertTrue(ui.text.orEmpty().startsWith("Apache License"))
    assertTrue(all.any { it.name == "org.jetbrains.kotlin:kotlin-stdlib" && it.text != null })
    assertTrue(all.all { it.licenses.isNotBlank() && it.text != null })
  }

  @Test
  fun linkedTabsAndScheduledTasksNeverAppearTwice() {
    fun entries(layout: TabLayout) = SettingsGroups(layout).filter("").flatMap { it.rows }
    val default = entries(TabLayout.Default)
    assertEquals(1, default.count { it == Setting.Scheduled })
    assertTrue(Setting.Issues !in default && Setting.Pulls !in default)
    val hidden = TabLayout.Default.setVisible(TabDestination.Pulls, false)
    assertTrue(entries(hidden).containsAll(listOf(Setting.Issues, Setting.Pulls)))
    val issues = entries(hidden.setVisible(TabDestination.Issues, true))
    assertTrue(Setting.Pulls !in issues && Setting.Issues !in issues)
    assertEquals(issues.distinct(), issues)
    val groups = SettingsGroups(TabLayout.Default)
    fun search(query: String) = groups.filter(query).flatMap { it.rows }
    assertTrue(groups.filter("") === groups.filter("  "))
    assertEquals(listOf(Setting.Threads), search("agents   inactive days"))
    assertEquals(listOf(Setting.Chat), search("FOLLOW-UP"))
    assertTrue(Setting.Inbox in search("inbox"))
    assertEquals(listOf(Setting.Chats), search("chats"))
    assertEquals(listOf(Setting.Usage), search("usage"))
    assertEquals(listOf(Setting.Pulls), search("pulls"))
    assertEquals(listOf(Setting.Scheduled), search("schedules"))
  }

  @Test
  fun searchFindsGlassOnlyInAppearanceAndPersistsTheChoice() {
    app.pair()
    compose.setContent { SettingsScreen(app.core, {}, {}, {}, {}) }
    app.waitFor("System")
    compose.onNodeWithText("Connections").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
    compose.onNodeWithContentDescription("Search settings").performClick()
    compose.onNode(hasSetTextAction()).assertHeightIsAtLeast(48.dp).performTextInput("liquid glass")
    compose.onNodeWithText("Labs").assertDoesNotExist()
    row("Appearance").assertTextContains("System").performClick()
    row("Liquid Glass").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
      .assertIsOn().performClick().assertIsOff()
    compose.onAllNodes(isToggleable()).assertCountEquals(1)
    assertEquals(false, DevicePreferences.get(compose.activity).appearance.state.value.liquidGlass)
    compose.onNodeWithContentDescription("Back").performClick()
    compose.onNode(hasSetTextAction()).assertTextContains("liquid glass")
  }

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun chatOffersExplicitChoicesWithoutChangingAnythingOnOpen() {
    app.pair()
    compose.setContent { SettingsScreen(app.core, {}, {}, {}, {}) }
    row("Chat").performClick()
    val before = app.core.followUp.value
    row("Your messages").performClick()
    assertEquals(before, app.core.followUp.value)
    compose.onNodeWithText("Send now to guide the current turn.").assertExists()
    compose.onNodeWithText("Send when the current turn ends.").assertExists()
    val queue = before == FollowUp.Steer
    compose.onNodeWithText(if (queue) "Queue" else "Steer").performClick()
    app.waitFor { app.core.followUp.value == if (queue) FollowUp.Queue else FollowUp.Steer }
    row("Your messages").assertTextContains(if (queue) "Queue" else "Steer")
  }

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun inactiveDaysAllowTappingAndEditingButNeverLeaveTheRange() {
    val days = mutableIntStateOf(1)
    compose.setContent { DayStepper(days.intValue, true) { days.intValue = it } }
    compose.onNodeWithContentDescription("Decrease inactive days").assertIsNotEnabled()
    compose.onNodeWithContentDescription("Increase inactive days").performClick()
    compose.onNodeWithText("2").performClick()
    for (invalid in listOf("0", "91", "")) {
      compose.onNodeWithContentDescription("Number of days").performTextReplacement(invalid)
      compose.onNodeWithText("Set days").assertIsNotEnabled()
    }
    compose.onNodeWithContentDescription("Number of days").performTextReplacement("90")
    compose.onNodeWithText("Set days").performClick()
    compose.onNodeWithText("90").assertExists()
    compose.onNodeWithContentDescription("Increase inactive days").assertIsNotEnabled()
    compose.onNodeWithContentDescription("Decrease inactive days").performClick()
    compose.onNodeWithText("89").assertExists()
  }
}
