import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import org.gradle.api.DefaultTask
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode

@CacheableTask
abstract class StripDataClassToStringTask : DefaultTask() {
  @get:Classpath
  abstract val allJars: ListProperty<RegularFile>

  @get:Classpath
  abstract val allDirs: ListProperty<Directory>

  @get:OutputFile
  abstract val output: RegularFileProperty

  @TaskAction
  fun strip() {
    val outFile = output.get().asFile
    outFile.parentFile.mkdirs()
    val seen = HashSet<String>()
    val services = LinkedHashMap<String, LinkedHashSet<String>>()
    fun recordService(name: String, bytes: ByteArray) {
      val lines = services.getOrPut(name) { LinkedHashSet() }
      bytes.decodeToString().lineSequence().forEach { line ->
        val trimmed = line.trim()
        if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) lines.add(trimmed)
      }
    }
    JarOutputStream(BufferedOutputStream(FileOutputStream(outFile))).use { jarOut ->
      for (dir in allDirs.get()) {
        val root = dir.asFile
        if (!root.isDirectory) continue
        root.walkTopDown().filter { it.isFile }.forEach { file ->
          val name = file.relativeTo(root).invariantSeparatorsPath
          val bytes = file.readBytes()
          if (name.startsWith("META-INF/services/")) {
            recordService(name, bytes)
            return@forEach
          }
          if (!seen.add(name)) return@forEach
          writeEntry(jarOut, name, maybeStrip(name, bytes))
        }
      }
      for (jar in allJars.get()) {
        val file = jar.asFile
        if (!file.isFile) continue
        JarFile(file).use { jarFile ->
          val entries = jarFile.entries()
          while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            val name = entry.name
            if (entry.isDirectory) continue
            if (name.startsWith("META-INF/services/")) {
              val bytes = jarFile.getInputStream(entry).use { it.readBytes() }
              recordService(name, bytes)
              continue
            }
            if (!seen.add(name)) continue
            val bytes = jarFile.getInputStream(entry).use { it.readBytes() }
            writeEntry(jarOut, name, maybeStrip(name, bytes))
          }
        }
      }
      for ((name, lines) in services) {
        writeEntry(jarOut, name, (lines.joinToString("\n") + "\n").encodeToByteArray())
      }
    }
  }

  private fun writeEntry(jarOut: JarOutputStream, name: String, bytes: ByteArray) {
    val outEntry = JarEntry(name)
    outEntry.time = 0L
    jarOut.putNextEntry(outEntry)
    jarOut.write(bytes)
    jarOut.closeEntry()
  }

  private fun maybeStrip(entryName: String, bytes: ByteArray): ByteArray {
    if (!entryName.endsWith(".class")) return bytes
    if (!entryName.startsWith("dev/deepu/fast/")) return bytes
    if (entryName.startsWith("dev/deepu/fast/core/reduce/Rejection")) return bytes
    if (entryName.startsWith("dev/deepu/fast/core/engine/StreamFault")) return bytes
    if (entryName.startsWith("dev/deepu/fast/core/engine/StreamKey")) return bytes
    if (entryName.startsWith("dev/deepu/fast/core/engine/BaseMismatch")) return bytes
    val reader = ClassReader(bytes)
    val writer = ClassWriter(reader, 0)
    val visitor = StripDataClassToStringVisitor(Opcodes.ASM9, writer)
    reader.accept(visitor, 0)
    return if (visitor.stripped) writer.toByteArray() else bytes
  }
}

private class StripDataClassToStringVisitor(api: Int, next: ClassVisitor) : ClassVisitor(api, next) {
  private var internalName = ""
  private var simpleName = ""
  private var eligible = false
  var stripped = false
    private set

  override fun visit(
    version: Int,
    access: Int,
    name: String,
    signature: String?,
    superName: String?,
    interfaces: Array<out String>?,
  ) {
    internalName = name
    simpleName = name.substringAfterLast('/').substringAfterLast('$')
    eligible = (access and (Opcodes.ACC_INTERFACE or Opcodes.ACC_ENUM or Opcodes.ACC_ABSTRACT or Opcodes.ACC_ANNOTATION)) == 0 &&
      simpleName.isNotEmpty()
    super.visit(version, access, name, signature, superName, interfaces)
  }

  override fun visitMethod(
    access: Int,
    name: String,
    descriptor: String,
    signature: String?,
    exceptions: Array<out String>?,
  ): MethodVisitor? {
    val isCandidate =
      eligible &&
        name == "toString" &&
        descriptor == "()Ljava/lang/String;" &&
        (access and Opcodes.ACC_PUBLIC) != 0 &&
        (access and (Opcodes.ACC_STATIC or Opcodes.ACC_ABSTRACT or Opcodes.ACC_SYNTHETIC or Opcodes.ACC_BRIDGE)) == 0
    if (!isCandidate) return super.visitMethod(access, name, descriptor, signature, exceptions)
    val prefix = "$simpleName("
    return object : MethodNode(api, access, name, descriptor, signature, exceptions) {
      override fun visitEnd() {
        super.visitEnd()
        if (isGeneratedDataClassToString(this, internalName, prefix)) {
          stripped = true
        } else {
          val target = this@StripDataClassToStringVisitor.cv?.visitMethod(access, name, descriptor, signature, exceptions)
          if (target != null) accept(target)
        }
      }
    }
  }
}

private fun isGeneratedDataClassToString(node: MethodNode, ownerName: String, prefix: String): Boolean {
  var matchesGeneratedFormat = false
  var insn = node.instructions.first
  while (insn != null) {
    when (insn) {
      is LineNumberNode -> return false
      is MethodInsnNode -> if (insn.name == "toString-impl" && insn.owner == ownerName) return false
      is InvokeDynamicInsnNode -> {
        if (insn.name == "makeConcatWithConstants") {
          val recipe = insn.bsmArgs?.firstOrNull() as? String
          if (recipe != null && recipe.startsWith(prefix) && '=' in recipe) {
            matchesGeneratedFormat = true
          }
        }
      }
      is LdcInsnNode -> {
        val value = insn.cst as? String
        if (value != null && value.startsWith(prefix) && '=' in value) {
          matchesGeneratedFormat = true
        }
      }
    }
    insn = insn.next
  }
  return matchesGeneratedFormat
}
