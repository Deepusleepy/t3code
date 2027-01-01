package dev.deepu.fast.app.glass

import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Test

class GlassTierTest {
  @Test
  fun preferenceAccessibilityPowerAndSdkGateInWindowGlass() {
    for (sdk in 30..36) {
      for (flags in 0..15) {
        val enabled = flags and 1 != 0
        val expected = when {
          !enabled -> GlassTier.Off
          sdk == 30 || flags != 1 -> GlassTier.Tier1Frosted
          sdk <= 32 -> GlassTier.Tier2Blurred
          else -> GlassTier.Tier3Refractive
        }
        val tier = resolveGlassTier(enabled, sdk, flags and 2 != 0, flags and 4 != 0, powerSave = flags and 8 != 0)
        val heat = if (flags and 8 != 0) PowerManager.THERMAL_STATUS_MODERATE else PowerManager.THERMAL_STATUS_LIGHT
        assertEquals(tier, resolveGlassTier(enabled, sdk, flags and 2 != 0, flags and 4 != 0, thermalStatus = heat))
        assertEquals("sdk=$sdk flags=$flags", expected, tier)
        assertEquals(expected == GlassTier.Tier2Blurred || expected == GlassTier.Tier3Refractive, tier.capturesBackdrop)
      }
    }
  }
}
