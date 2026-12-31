package dev.deepu.fast.core.auth

import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.net.string
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class PairingLinkTest {
  private fun ok(input: String) = (PairingLinks.parse(input) as PairingParse.Ok).target

  @Test
  fun hostedLinksSpendTheCodeOnlyAtTheNamedBackend() {
    val hosted = "https://app.t3.codes/pair?host=https%3A%2F%2Fdesk.example%3A8443&label=Desk#token=A%2BB"
    val expected = PairingTarget(Origin("https", "desk.example", 8443), "A+B")
    assertEquals(expected, ok(hosted))
    assertEquals(expected, ok("t3code://pair?pairingUrl=" + PairingLinks.formEncode(hosted)))
    assertIs<PairingParse.Invalid>(PairingLinks.parse("https://app.t3.codes/pair#token=PAIR"))
    assertIs<PairingParse.Invalid>(PairingLinks.parse("https://app.t3.codes/pair?host=#token=PAIR"))
    assertIs<PairingParse.Invalid>(PairingLinks.parse("https://app.t3.codes/pair?host=file:///tmp#token=PAIR"))
  }

  @Test
  fun directLinks() {
    assertEquals(PairingTarget(Origin("http", "192.168.1.20", 3773), "PAIR"), ok("http://192.168.1.20:3773/pair#token=PAIR"))
    assertEquals(PairingTarget(Origin("https", "dev.example.test", null), "PAIR"), ok("  https://dev.example.test/#token=PAIR \n"))
    assertEquals("A+B/C", ok("https://dev.example.test/#token=A%2BB%2FC").code)
    assertEquals("LEGACY", ok("https://dev.example.test/pair?token=LEGACY").code)
  }

  @Test
  fun onlyOneWrapperOfAPairingAppIsOpenedAndNeverAnEndlessOne() {
    val secure = "https://dev.example.test/#token=PAIR"
    assertEquals(ok(secure), ok("t3code://pair?pairingUrl=" + PairingLinks.formEncode(secure)))
    for (link in listOf(
      "t3code://pair?pairingUrl=https%3A%2F%2Fdev.example.test%2F%23token%3DPAIR",
      "t3code://pair?pairingUrl=https%3a%2f%2fdev.example.test%2f%23token%3dPAIR",
    )) {
      val target = assertIs<PairingParse.Ok>(PairingLinks.parse(link), link).target
      assertEquals("https://dev.example.test", target.origin.value)
      assertEquals("PAIR", target.code)
    }
    val inner = "pairingUrl=http%3A%2F%2F192.168.1.20%3A3773%2Fpair%23token%3DPAIR"
    val expected = PairingTarget(Origin("http", "192.168.1.20", 3773), "PAIR")
    for (wrapper in listOf("t3code://pair", "t3code-dev://pair/", "t3nitro://pair", "deepufast://connections")) assertEquals(expected, ok("$wrapper?$inner"))
    assertIs<PairingParse.Invalid>(PairingLinks.parse("evil://pair?$inner"))
    assertIs<PairingParse.Invalid>(PairingLinks.parse("t3code://threads?$inner"))
    assertIs<PairingParse.Invalid>(PairingLinks.parse("t3code://pair?pairingUrl=" + PairingLinks.formEncode("t3code://pair?$inner")))
    assertIs<PairingParse.Invalid>(PairingLinks.parse("t3code://pair?pairingUrl=".repeat(20_000) + "http://h#token=1"))
    assertIs<PairingParse.Invalid>(PairingLinks.parse("http://192.168.1.20:3773/pair#token=" + "A".repeat(10_000)))
    assertIs<PairingParse.Invalid>(PairingLinks.parse("192.168.1.20", "A".repeat(10_000)))
  }

  @Test
  fun theHostedAppIsNeverAHostHoweverItIsNamed() {
    assertIs<PairingParse.Invalid>(PairingLinks.parse("https://app.t3.codes./pair#token=PAIR"))
    assertIs<PairingParse.Invalid>(PairingLinks.parse("https://desk.example/pair?host=https%3A%2F%2Fapp.t3.codes#token=PAIR"))
    assertIs<PairingParse.Invalid>(PairingLinks.parse("https://app.t3.codes.", "PAIR"))
  }

  @Test
  fun addressAndCodeInferScheme() {
    assertEquals("http://192.168.1.20:3773", ok("192.168.1.20:3773 PAIR").origin.value)
    assertEquals("https://box.tailnet.ts.net", ok("box.tailnet.ts.net PAIR").origin.value)
    assertEquals("http://[fd7a::1]:3773", ok("[fd7a::1]:3773 PAIR").origin.value)
    assertEquals("https://dev.example.test", ok("https://dev.example.test:443 PAIR").origin.value)
  }

  @Test
  fun aTypedAddressIsWhereTheCodeGoesWhateverItsQuerySays() {
    val typed = assertIs<PairingParse.Ok>(PairingLinks.parse("https://desk.example/pair?host=https%3A%2F%2Felsewhere.example&token=OTHER", " PAIR "))
    assertEquals(PairingTarget(Origin("https", "desk.example", null), "PAIR"), typed.target)
    assertIs<PairingParse.Invalid>(PairingLinks.parse("https://app.t3.codes/pair?host=https%3A%2F%2Fdesk.example", "PAIR"))
  }

  @Test
  fun aWebSocketAddressPairsOverItsHttpTwin() {
    assertEquals("http://192.168.1.20:3773", ok("ws://192.168.1.20:3773/#token=PAIR").origin.value)
    assertEquals("https://desk.example", ok("wss://desk.example:443 PAIR").origin.value)
  }

  @Test
  fun rejectsMissingCodeAndJunk() {
    assertIs<PairingParse.Invalid>(PairingLinks.parse("https://dev.example.test/"))
    assertIs<PairingParse.Invalid>(PairingLinks.parse(""))
    assertIs<PairingParse.Invalid>(PairingLinks.parse("mailto:someone"))
  }

  @Test
  fun pairingFormMatchesTheContractEncoding() {
    assertEquals(Golden.json("auth/token-exchange-form").string("form"), tokenForm("PAIR", pairing = true))
  }

  @Test
  fun webSocketUrlCarriesProtocol() {
    assertEquals(
      "wss://dev.example.test/ws?orchestrationProtocol=2&clientSurface=mobile&clientDeviceType=phone&clientOs=android",
      webSocketUrl(Origin("https", "dev.example.test", null)),
    )
    assertEquals("ws://192.168.1.20:3773/ws?orchestrationProtocol=2&clientSurface=mobile&clientDeviceType=phone&clientOs=android", webSocketUrl(Origin("http", "192.168.1.20", 3773)))
  }
}
