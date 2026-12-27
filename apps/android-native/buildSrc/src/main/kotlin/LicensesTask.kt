import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.w3c.dom.Element

/**
 * Writes `licenses.txt` into an assets folder: every library the app ships, its declared licenses,
 * the license texts and NOTICE files found inside the libraries, and the app's own license. Records
 * are split by U+001E and fields by U+001F. A shipped library that declares no license fails the build.
 */
@CacheableTask
abstract class LicensesTask : DefaultTask() {
  /** [locatedModules] of the shipped runtime classpath. */
  @get:Internal abstract val libraries: ListProperty<String>

  @get:Input abstract val libraryCoordinates: ListProperty<String>

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  abstract val libraryFiles: ConfigurableFileCollection

  /** [locatedModules] of every shipped library's POM. */
  @get:Internal abstract val poms: ListProperty<String>

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  abstract val pomFiles: ConfigurableFileCollection

  /** Libraries whose own POM names no license because they inherit it from a parent POM: `group:name` to `name\nurl`. */
  @get:Input abstract val licensedByParentPom: MapProperty<String, String>

  @get:Input abstract val appName: Property<String>

  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val appLicense: RegularFileProperty

  @get:Input abstract val appLicenseName: Property<String>

  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  private class Library(val id: String, val name: String, val version: String, val licenses: List<Pair<String, String>>, val texts: List<String>, val notices: List<String>)

  @TaskAction
  fun write() {
    val pomOf = poms.get().associate { it.substringBefore(SEP) to File(it.substringAfter(SEP)) }
    val filesOf = libraries.get().groupBy({ it.substringBefore(SEP) }, { File(it.substringAfter(SEP)) })
    val found =
      filesOf.toSortedMap().map { (id, files) ->
        val pom = pomOf[id] ?: throw GradleException("No POM resolved for $id, so its license is unknown.")
        val (group, name, version) = id.split(':')
        val inherited = licensedByParentPom.get()["$group:$name"]?.split('\n')?.let { listOf(it[0] to it.getOrElse(1) { "" }) }
        val licenses = licensesIn(pom).ifEmpty { inherited.orEmpty() }
        if (licenses.isEmpty()) throw GradleException("$id ships in the app but its POM declares no license.")
        val texts = ArrayList<String>()
        val notices = ArrayList<String>()
        for (file in files) collect(file, texts, notices)
        Library(id, "$group:$name", version, licenses, texts, notices)
      }
    val textIds = LinkedHashMap<String, Int>()
    fun textId(text: String) = textIds.getOrPut(text.trim()) { textIds.size }
    val byLicense = HashMap<String, Int>()
    for (library in found) {
      val text = library.texts.firstOrNull() ?: continue
      val id = textId(text)
      for ((name, _) in library.licenses) byLicense.putIfAbsent(canonical(name), id)
    }
    val out = StringBuilder()
    fun record(vararg fields: String) {
      out.append(RS)
      fields.joinTo(out, US.toString())
    }
    record("L", appName.get(), "", appLicenseName.get(), "", textId(appLicense.get().asFile.readText()).toString(), "")
    for (library in found) {
      val text = library.texts.firstOrNull()?.let(::textId) ?: library.licenses.firstNotNullOfOrNull { byLicense[canonical(it.first)] }
      record(
        "L",
        library.name,
        library.version,
        library.licenses.joinToString("\n") { it.first },
        library.licenses.mapNotNull { it.second.ifEmpty { null } }.distinct().joinToString("\n"),
        text?.toString().orEmpty(),
        library.notices.distinct().joinToString("\n\n"),
      )
    }
    for ((text, id) in textIds) record("T", id.toString(), text)
    val dir = outputDir.get().asFile
    dir.deleteRecursively()
    dir.mkdirs()
    File(dir, "licenses.txt").writeText(out.toString())
  }

  private fun licensesIn(pom: File): List<Pair<String, String>> {
    val factory = DocumentBuilderFactory.newInstance()
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    val document = factory.newDocumentBuilder().parse(pom)
    val nodes = document.getElementsByTagName("license")
    return (0 until nodes.length).mapNotNull { index ->
      val license = nodes.item(index) as? Element ?: return@mapNotNull null
      val name = license.getElementsByTagName("name").item(0)?.textContent?.trim().orEmpty()
      val url = license.getElementsByTagName("url").item(0)?.textContent?.trim().orEmpty()
      if (name.isEmpty() && url.isEmpty()) null else name.ifEmpty { url } to url
    }
  }

  private fun collect(file: File, texts: MutableList<String>, notices: MutableList<String>) {
    if (!file.isFile || !(file.name.endsWith(".jar") || file.name.endsWith(".zip"))) return
    ZipFile(file).use { zip ->
      for (entry in zip.entries().asSequence().filter { !it.isDirectory }.sortedBy { it.name }) {
        val base = entry.name.substringAfterLast('/').uppercase()
        val into = when {
          base.startsWith("LICENSE") || base.startsWith("COPYING") -> texts
          base.startsWith("NOTICE") -> notices
          else -> continue
        }
        into += zip.getInputStream(entry).use { it.readBytes().decodeToString() }.trim()
      }
    }
  }

  private fun canonical(name: String): String = if ("apache" in name.lowercase()) "Apache-2.0" else name

  private companion object {
    const val RS = '\u001E'
    const val US = '\u001F'
  }
}

private const val SEP = '\u0000'

/** `group:name:version` and the file of each Maven module artifact in [found], in a form the configuration cache can store. */
fun locatedModules(found: Set<ResolvedArtifactResult>): List<String> =
  found.mapNotNull { artifact ->
    val id = artifact.id.componentIdentifier as? ModuleComponentIdentifier ?: return@mapNotNull null
    "${id.group}:${id.module}:${id.version}$SEP${artifact.file.absolutePath}"
  }

/** The POM coordinates of each Maven module artifact in [found]. */
fun pomCoordinates(found: Set<ResolvedArtifactResult>): List<String> =
  found.mapNotNull { artifact -> (artifact.id.componentIdentifier as? ModuleComponentIdentifier)?.let { "${it.group}:${it.module}:${it.version}@pom" } }

/** Sorted `group:name:version` coordinates of each Maven module artifact in [found] for relocatable build cache keys. */
fun sortedCoordinates(found: Set<ResolvedArtifactResult>): List<String> =
  found.mapNotNull { artifact -> (artifact.id.componentIdentifier as? ModuleComponentIdentifier)?.let { "${it.group}:${it.module}:${it.version}" } }.distinct().sorted()
