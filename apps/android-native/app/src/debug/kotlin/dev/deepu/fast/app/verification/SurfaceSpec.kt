package dev.deepu.fast.app.verification

enum class SurfaceTier(val requirements: List<String>) {
  RootTab(listOf("root header", "bottom dock", "no Back")),
  PushedPage(listOf("full screen", "top-left circular glass Back", "no dock", "no bottom Back pill")),
  PullDownPanel(listOf("below title", "reveal down", "swipe up to dismiss")),
  BottomSheet(listOf("FastSheet", "grabber", "header or top-right close", "drag to dismiss", "IME safe")),
  AnchoredPopover(listOf("measured in-tree anchor", "no collisions", "auto-dismiss")),
}

enum class NodeAuditStatus { CLEAN, NEEDS_MIGRATION, BROKEN_IN_B3 }

enum class ChromeRole { Header, Action, Search, Close, Segments, Dock, NewThread, Heading, Panel, Picker, Menu, Composer }
enum class MaterialSpec { GlassCircle, GlassCapsule, GlassSearchBar, GlassPanel, RefractiveComposer, Canvas }
enum class PressSpec { Foreground, SelectionOnly, None }
enum class AnchorSpec { Top, Trailing, Bottom, Canvas, Trigger, TopRightPopover, PullDownPanel, AboveComposer }
enum class MotionSpec { Fixed, SlideThumb, ExpandSearch, RevealDown, FromTrigger, BottomSheet, ExpandLeft }

data class ChromeSpec(
  val control: String,
  val role: ChromeRole,
  val material: MaterialSpec,
  val press: PressSpec,
  val anchor: AnchorSpec,
  val motion: MotionSpec,
  val heightDp: Int? = null,
)

data class SitemapNode(
  val id: String,
  val title: String,
  val tier: SurfaceTier,
  val sourceSymbol: String,
  val entryPoints: List<String>,
  val requiredStates: List<String>,
  val allowsIme: Boolean,
  val chrome: List<ChromeSpec>,
  val status: NodeAuditStatus,
  val bindings: List<String>,
)
