import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

@CacheableTask
abstract class VerifyNoPerfMarksTask : DefaultTask() {
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val mapping: RegularFileProperty

  @get:OutputFile
  abstract val reportFile: RegularFileProperty

  @TaskAction
  fun verify() {
    val hits = mapping.get().asFile.useLines { lines -> lines.filter { "PerfMarks" in it }.take(10).toList() }
    reportFile.get().asFile.apply { parentFile.mkdirs() }.writeText("perfMarksLines=${hits.size}\n")
    if (hits.isNotEmpty()) {
      throw GradleException("PerfMarks survived R8 in a shipping release build:\n  ${hits.joinToString("\n  ")}")
    }
  }
}

@CacheableTask
abstract class VerifyStartDexTask : DefaultTask() {
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val apks: DirectoryProperty

  @get:Input
  abstract val maxBytes: Property<Long>

  @get:Input
  abstract val maxTotalDexBytes: Property<Long>

  @get:OutputFile
  abstract val reportFile: RegularFileProperty

  @TaskAction
  fun verify() {
    val apk = apks.get().asFile.walk().single { it.extension == "apk" }
    val (size, totalDexBytes) = ZipFile(apk).use { zip ->
      val entry = zip.getEntry("classes.dex") ?: throw GradleException("Missing classes.dex in the release APK.")
      if (entry.method != ZipEntry.STORED || entry.compressedSize != entry.size) {
        throw GradleException("classes.dex must be stored uncompressed in the release APK.")
      }
      val total = zip.entries().asSequence()
        .filter { it.name.startsWith("classes") && it.name.endsWith(".dex") }
        .sumOf { it.size }
      entry.size to total
    }
    reportFile.get().asFile.apply { parentFile.mkdirs() }.writeText("startDexBytes=$size\ntotalDexBytes=$totalDexBytes\n")
    if (size > maxBytes.get()) {
      throw GradleException("The start dex is $size bytes, over the limit of ${maxBytes.get()}. Every byte of it is read at a cold start.")
    }
    if (totalDexBytes > maxTotalDexBytes.get()) {
      throw GradleException("Uncompressed DEX files total $totalDexBytes bytes, over the limit of ${maxTotalDexBytes.get()}.")
    }
  }
}

@CacheableTask
abstract class VerifyBaselineProfileTask : DefaultTask() {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val sourceProfiles: ConfigurableFileCollection

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val programJars: ListProperty<RegularFile>

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val programDirs: ListProperty<Directory>

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val bootClasspath: ListProperty<RegularFile>

  @get:Input
  abstract val prune: Property<Boolean>

  @get:OutputFile
  abstract val reportFile: RegularFileProperty

  private class Program(val members: Map<String, Set<String>>, val platform: Set<String>) {
    fun has(type: String) = type in members || type in platform
  }

  private fun readClass(bytes: ByteArray, members: HashMap<String, HashSet<String>>) {
    val reader = ClassReader(bytes)
    val own = members.getOrPut(reader.className) { HashSet() }
    reader.accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor? {
          own.add(name + descriptor)
          return null
        }
      },
      ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
    )
  }

  private fun isProgramClass(path: String) = path.endsWith(".class") && !path.startsWith("META-INF/") && !path.endsWith("module-info.class")

  private fun loadProgram(): Program {
    val members = HashMap<String, HashSet<String>>(1 shl 15)
    for (jar in programJars.get()) {
      ZipFile(jar.asFile).use { zip ->
        for (entry in zip.entries()) {
          if (isProgramClass(entry.name)) readClass(zip.getInputStream(entry).use { it.readBytes() }, members)
        }
      }
    }
    for (dir in programDirs.get()) {
      val root = dir.asFile
      root.walkTopDown().filter { it.isFile && isProgramClass(it.relativeTo(root).invariantSeparatorsPath) }.forEach { readClass(it.readBytes(), members) }
    }
    val platform = HashSet<String>(1 shl 15)
    for (jar in bootClasspath.get()) {
      ZipFile(jar.asFile).use { zip ->
        for (entry in zip.entries()) if (entry.name.endsWith(".class")) platform.add(entry.name.removeSuffix(".class"))
      }
    }
    return Program(members, platform)
  }

  private val d8SyntheticClassMarkers = listOf("\$\$ExternalSynthetic", "\$\$InternalSynthetic", "\$-CC")
  private val d8LambdaForwarderPrefix = "\$r8\$lambda\$"
  private val d8SyntheticMethodPrefixes = listOf("\$r8\$", "-\$\$Nest\$")
  private val descriptorType = Regex("L([^;]+);")

  private fun typesResolve(member: String, program: Program) =
    descriptorType.findAll(member, member.indexOf('(').coerceAtLeast(0)).all { program.has(it.groupValues[1]) }

  private fun globToRegex(pattern: String): Regex {
    val out = StringBuilder(pattern.length + 16).append('^')
    var i = 0
    while (i < pattern.length) {
      val c = pattern[i]
      when {
        c == '*' && pattern.getOrNull(i + 1) == '*' -> out.append(".*").also { i++ }
        c == '*' -> out.append("[^/;(]*")
        c == '?' -> out.append("[^/;(]")
        else -> out.append(Regex.escape(c.toString()))
      }
      i++
    }
    return Regex(out.append('$').toString())
  }

  private fun resolves(rule: String, program: Program, allMethods: Lazy<List<String>>): Boolean {
    val type = rule.substringBefore("->").removePrefix("L").removeSuffix(";")
    val member = rule.substringAfter("->", "")
    if ('*' in rule || '?' in rule) {
      val regex = globToRegex(rule)
      return if (member.isEmpty()) program.members.keys.any { regex.matches("L$it;") } else allMethods.value.any(regex::matches)
    }
    val syntheticAt = d8SyntheticClassMarkers.map(type::indexOf).filter { it > 0 }.minOrNull()
    if (syntheticAt != null) return program.has(type.substring(0, syntheticAt)) && typesResolve(member, program)
    if (member.isEmpty()) return program.has(type)
    val declared = program.members[type] ?: return type in program.platform
    if (member in declared) return true
    val d8AccessibleLambdaSuffix = "$" + type.replace('/', '-') + "("
    if (d8AccessibleLambdaSuffix in member) return member.replace(d8AccessibleLambdaSuffix, "(") in declared
    if (member.startsWith(d8LambdaForwarderPrefix)) {
      val descriptor = member.substring(member.indexOf('('))
      val receiverFirst = "(L$type;"
      return declared.any {
        val implDescriptor = it.substring(it.indexOf('('))
        "lambda$" in it && (implDescriptor == descriptor || descriptor.startsWith(receiverFirst) && implDescriptor == "(" + descriptor.removePrefix(receiverFirst))
      }
    }
    return d8SyntheticMethodPrefixes.any(member::startsWith) && typesResolve(member, program)
  }

  @TaskAction
  fun verify() {
    val program = loadProgram()
    val allMethods = lazy { program.members.flatMap { (type, members) -> members.map { "L$type;->$it" } } }
    var checkedRules = 0
    val deadRules = ArrayList<String>()
    for (file in sourceProfiles.files) {
      if (!file.exists()) continue
      val kept = ArrayList<String>()
      val deadBefore = deadRules.size
      for (raw in file.readText().split('\n')) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) {
          kept.add(raw)
          continue
        }
        checkedRules++
        if (resolves(line.trimStart('H', 'S', 'P'), program, allMethods)) kept.add(raw) else deadRules.add("${file.name}: $line")
      }
      if (prune.get() && deadRules.size > deadBefore) file.writeText(kept.joinToString("\n"))
    }
    if (checkedRules == 0) {
      throw GradleException("No baseline profile rules found in ${sourceProfiles.files.map { it.path }}.")
    }
    val areas =
      deadRules.groupingBy {
        it.substringAfter(": ").trimStart('H', 'S', 'P').removePrefix("L").substringBefore(';').substringBefore('$').substringBeforeLast('/')
      }.eachCount()
    val report = reportFile.get().asFile
    report.parentFile.mkdirs()
    report.writeText(
      buildString {
        append("classes=${program.members.size} checked=$checkedRules dead=${deadRules.size} pruned=${if (prune.get()) deadRules.size else 0}\n")
        areas.entries.sortedByDescending { it.value }.forEach { append("area ${it.value} ${it.key}\n") }
        deadRules.forEach { append("dead ").append(it).append('\n') }
      }
    )
    logger.lifecycle("baseline profile: classes=${program.members.size} checked=$checkedRules dead=${deadRules.size}${if (prune.get()) " pruned" else ""} (${report.path})")
    if (deadRules.isNotEmpty() && !prune.get()) {
      val preview = deadRules.take(25).joinToString("\n  ")
      val suffix = if (deadRules.size > 25) "\n  ... +${deadRules.size - 25} more in ${report.path}" else ""
      throw GradleException("${deadRules.size} of $checkedRules baseline profile rules name classes or methods the release build does not ship:\n  $preview$suffix")
    }
  }
}
