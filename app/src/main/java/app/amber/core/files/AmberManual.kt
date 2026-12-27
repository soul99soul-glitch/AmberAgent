package app.amber.core.files

import app.amber.core.settings.AMBER_MANUAL
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

/** Only the app owns this directory. Never upgrade or remove a user skill by name. */
internal fun installAmberManual(noBackupDir: File, readAsset: (String) -> ByteArray): File {
    val root = noBackupDir.resolve(AMBER_MANUAL)
    val manifest = readAsset("SKILL.md")
    val fields = SkillFrontmatterParser.parse(manifest.decodeToString())
    require(fields["name"] == AMBER_MANUAL)
    val chapters = SkillFrontmatterParser.readResources(fields)
    require(chapters.isNotEmpty())
    val files = chapters.associateWith(readAsset) + ("SKILL.md" to manifest)

    root.mkdirs()
    val previous = root.listFiles().orEmpty().filter { it.isDirectory }
    val current = previous.firstOrNull { dir ->
        dir.name.startsWith("edition-") &&
            dir.walkTopDown().count { it.isFile } == files.size &&
            files.all { (path, bytes) ->
                val file = dir.resolve(path)
                file.isFile && file.readBytes().contentEquals(bytes)
            }
    } ?: run {
        val staging = Files.createTempDirectory(root.toPath(), "staging-")
        try {
            files.forEach { (path, bytes) ->
                val target = staging.resolve(path).toFile()
                target.parentFile?.mkdirs()
                target.writeBytes(bytes)
            }
            val target = root.resolve("edition-${UUID.randomUUID()}").toPath()
            try {
                Files.move(staging, target, ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staging, target)
            }.toFile()
        } finally {
            staging.toFile().deleteRecursively()
        }
    }
    previous.filter { it != current }.forEach { it.deleteRecursively() }
    return current
}
