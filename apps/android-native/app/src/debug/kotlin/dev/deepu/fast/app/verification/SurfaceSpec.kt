package dev.deepu.fast.app.verification

enum class SurfaceTier(val requirements: List<String>) {
  RootTab(listOf("root header", "bottom dock", "no Back")),
  PushedPage(listOf("full screen", "top-left circular glass Back", "no dock", "no bottom Back pill")),
  BottomSheet(listOf("FastSheet", "grabber", "header or top-right close", "drag to dismiss", "IME safe")),
  AnchoredPopover(listOf("measured in-tree anchor", "no collisions", "auto-dismiss")),
}

enum class NodeAuditStatus { CLEAN, NEEDS_MIGRATION, BROKEN_IN_B3 }

data class SitemapNode(
  val id: String,
  val title: String,
  val tier: SurfaceTier,
  val sourceSymbol: String,
  val entryPoints: List<String>,
  val requiredStates: List<String>,
  val allowsIme: Boolean,
  val expectedGlass: Boolean,
  val status: NodeAuditStatus,
  val bindings: List<String>,
)
