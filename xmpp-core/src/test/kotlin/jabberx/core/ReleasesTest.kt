package jabberx.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ReleasesTest {
  @get:Rule val folder = TemporaryFolder()
  private val apk = ByteArray(1000) { it.toByte() }
  private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

  private fun release(version: String, file: String = "JabberX-$version-arm64-v8a.apk", digest: String = "sha256:${sha(apk)}", draft: Boolean = false) =
    """{"tag_name":"v$version","draft":$draft,"prerelease":true,"html_url":"https://github.com/o/r/releases/tag/v$version","assets":[
      {"name":"SHA256SUMS","state":"uploaded","size":5,"digest":"sha256:${"0".repeat(64)}","browser_download_url":"https://github.com/sums"},
      {"name":"$file","state":"uploaded","size":1000,"digest":"$digest","browser_download_url":"https://github.com/$file"}]}"""

  private inner class Fake(var list: String) : Releases.Source {
    var served = apk
    var cutAt = 0
    val starts = ArrayList<Long>()
    override fun text(url: String, limit: Int) = list
    override fun redirect(url: String) = if (url.startsWith("https://github.com/")) "https://cdn.example.org/x" else null
    override fun get(url: String, file: File, progress: (Long, Long) -> Unit) {
      assertEquals("https://cdn.example.org/x", url)
      val have = file.length().toInt(); starts += have.toLong()
      if (cutAt > 0) { file.appendBytes(served.copyOfRange(have, cutAt)); cutAt = 0; throw IOException("reset") }
      file.appendBytes(served.copyOfRange(have, served.size)); progress(served.size.toLong(), served.size.toLong())
    }
  }
  private fun releases(web: Fake, suffix: String = "-arm64-v8a.apk") = Releases("https://api.example.org/releases", suffix, File(folder.root, "updates"), web)

  @Test fun newestSuitableReleaseIsFound() {
    val list = "[" + listOf(release("0.9.0"), release("0.10.0"), release("0.12.0", draft = true), release("0.11.0", "JabberX-0.11.0-lollipop-armeabi-v7a.apk"), release("0.13.0", digest = "")).joinToString(",") + "]"
    val r = releases(Fake(list))
    assertEquals("0.10.0", r.newer("0.9.9")!!.version)
    assertNull(r.newer("0.10.0")); assertNull("Не повертає до старішої", r.newer("1.0.0"))
    assertEquals("0.11.0", releases(Fake(list), "-lollipop-armeabi-v7a.apk").newer("0.9.0")!!.version)
    assertNull("Місцева збірка", r.newer("0.29.3.1840"))
    assertNull(releases(Fake("[]")).newer("0.1.0"))
    try { releases(Fake("<html>")).newer("0.1.0"); fail() } catch (_: IOException) {}
  }

  @Test fun addressComesFromTheDownloadPage() {
    assertEquals("https://api.github.com/repos/some/fork-1/releases", Releases.addressOf("https://github.com/some/fork-1/releases"))
    assertNull(Releases.addressOf("https://example.org/releases"))
  }

  @Test fun brokenDownloadGoesOn() {
    val web = Fake("[${release("0.2.0")}]").apply { cutAt = 400 }
    val r = releases(web); val found = r.newer("0.1.0")!!
    assertFalse(r.hasFiles())
    r.download(found) { done, total -> assertTrue(done <= total) }
    assertEquals(listOf(0L, 400L), web.starts)
    assertTrue(r.isReady(found)); assertArrayEquals(apk, r.file(found).readBytes())
    r.download(found) { _, _ -> }; assertEquals("Удруге не завантажується", 2, web.starts.size)
    r.clean(found); assertTrue(r.hasFiles()); r.clean(null); assertFalse(r.hasFiles())
  }

  @Test fun replacedFileIsRejected() {
    for (bad in listOf(ByteArray(1000) { 1 }, ByteArray(2000))) {
      val r = releases(Fake("[${release("0.2.0")}]").apply { served = bad }); val found = r.newer("0.1.0")!!
      try { r.download(found) { _, _ -> }; fail() } catch (_: IOException) {}
      assertFalse(r.isReady(found)); assertFalse(r.file(found).exists()); assertFalse("Зіпсоване не лишається", r.hasFiles())
    }
  }
}
