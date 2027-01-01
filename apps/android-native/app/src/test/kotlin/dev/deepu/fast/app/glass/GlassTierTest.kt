package dev.deepu.fast.app.glass

import org.junit.Assert.assertEquals
import org.junit.Test

class GlassTierTest {
  @Test
  fun preferenceWinsAndEveryConstraintIndependentlyDisablesCapture() {
    for (sdk in 30..36) {
      for (flags in 0..15) {
        for (thermal in 0..6) {
          val enabled = flags and 1 != 0
          val expected = when {
            !enabled -> GlassTier.Off
            sdk == 30 || flags != 1 || thermal >= 2 -> GlassTier.Tier1Frosted
            sdk <= 32 -> GlassTier.Tier2Blurred
            else -> GlassTier.Tier3Refractive
          }
          val tier = resolveGlassTier(enabled, sdk, flags and 2 != 0, thermal, flags and 4 == 0, flags and 8 != 0)
          assertEquals("sdk=$sdk flags=$flags thermal=$thermal", expected, tier)
          assertEquals(expected == GlassTier.Tier2Blurred || expected == GlassTier.Tier3Refractive, tier.capturesBackdrop)
        }
      }
    }
  }
}
