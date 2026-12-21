package dev.deepu.fast.core.files

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileLinksTest {
  @Test
  fun aLinkToAFileOpensItAtItsLineAndEveryOtherLinkStaysAWebLink() {
    assertEquals(FileLink("src/app.ts", 12), FileLinks.ofUrl("src/app.ts:12:5"))
    assertEquals(FileLink("src/app.ts", 42, 64), FileLinks.ofUrl("src/app.ts:42-64"))
    assertEquals(FileLink("src/app.ts", 12, 14), FileLinks.ofUrl("./src/app.ts#L12C5-L14C2".removePrefix("./")))
    assertEquals(FileLink("app.ts", 3), FileLinks.ofUrl("app.ts:3"))
    assertEquals(FileLink("/work/my app/a.ts", 7), FileLinks.ofUrl("file:///work/my%20app/a.ts#L7"))
    assertEquals(FileLink("docs/線 100%.md"), FileLinks.ofUrl("docs/%E7%B7%9A%20100%.md"))
    assertEquals(FileLink("C:\\work\\a.ts", 9), FileLinks.ofUrl("C:\\work\\a.ts:9"))
    for (web in listOf("https://example.com/a.ts:3", "mailto:a@b.co", "t3-context://v1/review-comment/1", "#heading", "//cdn.example.com/x.js", "example.com/docs", "localhost:3000", "plain")) {
      assertNull(FileLinks.ofUrl(web), web)
    }
  }

  @Test
  fun inlineCodeIsAFileOnlyWhenItReadsLikeOne() {
    assertEquals(FileLink("src/feed/FeedList.tsx", 10), FileLinks.ofCode("src/feed/FeedList.tsx:10"))
    assertEquals(FileLink("(group)/[id]/+page.svelte"), FileLinks.ofCode("(group)/[id]/+page.svelte"))
    assertEquals(FileLink("/Users/me/app/a.ts"), FileLinks.ofCode("/Users/me/app/a.ts"))
    assertEquals(FileLink("docker/Dockerfile"), FileLinks.ofCode("docker/Dockerfile"))
    assertEquals(FileLink("app.ts", 3), FileLinks.ofCode("app.ts:3"))
    for (code in listOf("foo.bar", "app.ts", "origin/main", "/compact", "/api/users/me", "npm run build", "a/b", "https://x.dev/a.ts", "\$HOME/.zshrc", "v1/2.5", "x.com/a.ts", "127.0.0.1:80", "call(a/b.c)", "src/.../a.ts", "make&&./run.sh")) {
      assertNull(FileLinks.ofCode(code), code)
    }
  }

  @Test
  fun aPathIsPlacedInItsWorkspaceOrSaidToBeOutsideIt() {
    val root = "/Users/me/work/app"
    fun place(path: String) = FileLinks.placeIn(root, "/Users/me", path)
    assertEquals("src/a.ts", place("src/a.ts"))
    assertEquals("src/a.ts", place("./src/../src/a.ts"))
    assertEquals("src/a.ts", place("/Users/me/work/app/src/a.ts"))
    assertEquals("src/a.ts", place("~/work/app/src/a.ts"))
    assertEquals("/Users/me/work/app-2/a.ts", place("/Users/me/work/app-2/a.ts"))
    assertEquals("/Users/me/work/other/a.ts", place("../other/a.ts"))
    assertEquals("/Users/me/notes.md", FileLinks.placeIn(root, null, "~/notes.md"))
    assertEquals("~/notes.md", FileLinks.placeIn("/srv/app", null, "~/notes.md"))
    assertNull(place("../../../../../../a.ts"))
    assertEquals("src/a.ts", FileLinks.placeIn("C:\\Work\\App", null, "c:\\work\\app\\src\\a.ts"))
    assertTrue(FileLinks.isInside("src/a.ts"))
    for (outside in listOf("/etc/hosts", "~/notes.md", "C:/x/a.ts")) assertFalse(FileLinks.isInside(outside), outside)
  }
}
