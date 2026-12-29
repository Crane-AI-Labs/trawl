package trawl.desktop.clean

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OsTrashTest {
  private val dirs = ArrayList<File>()

  private fun tmpDir(prefix: String): File = Files.createTempDirectory(prefix).toFile().canonicalFile.also { dirs += it }

  @AfterTest fun cleanUp() {
    dirs.forEach { it.deleteRecursively() }
    dirs.clear()
  }

  private fun indexedOf(id: Long, file: File): IndexedFile = IndexedFile(
    id = id,
    uri = file.toPath().toAbsolutePath().normalize().toUri().toString(),
    relativePath = "",
    name = file.name,
    kind = FileKind.DOCUMENT,
    mimeType = null,
    sizeBytes = file.length().coerceAtLeast(100L),
    modifiedMillis = file.lastModified(),
  )

  @Test fun returnsOnlyActuallyTrashedIdsAndSurfacesErrorsExplicitly() {
    val root = tmpDir("trawl-trash-test")
    val ok1 = File(root, "ok1.pdf").apply { writeBytes(ByteArray(500)) }
    val failFile = File(root, "locked.pdf").apply { writeBytes(ByteArray(800)) }
    val ok2 = File(root, "ok2.pdf").apply { writeBytes(ByteArray(300)) }

    val moved = ArrayList<File>()
    var permanentCalled = false
    val trash = OsTrash(
      mover = { f ->
        if (f.name == "locked.pdf") {
          Result.failure(IOException("Permission denied moving to Trash"))
        } else {
          moved += f
          Result.success(Unit)
        }
      },
      permanentDeleter = {
        permanentCalled = true
        Result.failure(AssertionError("moveToTrash must never invoke permanentDeleter"))
      },
      log = {},
    )

    val outcome = trash.moveToTrash(listOf(indexedOf(1, ok1), indexedOf(2, failFile), indexedOf(3, ok2)))

    assertFalse(permanentCalled, "moveToTrash must NEVER call permanentDeleter")
    assertEquals(listOf(1L, 3L), outcome.trashedIds)
    assertEquals(800L, outcome.trashedBytes)
    assertEquals(listOf(failFile.absolutePath), outcome.failedPaths)
    assertTrue(outcome.errors[failFile.absolutePath]?.contains("Permission denied") == true)
    assertEquals(listOf(ok1, ok2), moved)
    assertTrue(failFile.exists())
  }

  @Test fun defaultMoverNeverCallsPermanentDelete() {
    val root = tmpDir("trawl-trash-missing")
    val missing = File(root, "already-gone.pdf")
    val res = OsTrash.defaultMoveToOsTrash(missing)
    assertTrue(res.isFailure)
    assertTrue(res.exceptionOrNull()?.message?.contains("no longer exists") == true)

    val src = File("src/main/kotlin/trawl/desktop/clean/OsTrash.kt").readText()
    val moveFn = src.substringAfter("fun defaultMoveToOsTrash(")
    assertFalse("Files.delete" in moveFn, "defaultMoveToOsTrash must NEVER call Files.delete")
    assertFalse(".delete(" in moveFn, "defaultMoveToOsTrash must NEVER call File.delete")
  }

  @Test fun deletePermanentlyDeletesRegularFilesAndRefusesDirectoriesSymlinksAndMissingFiles() {
    val root = tmpDir("trawl-perm-del")
    val regular = File(root, "dup.pdf").apply { writeBytes(ByteArray(640)) }
    val dir = File(root, "subdir").apply { mkdirs() }
    val target = File(root, "target.txt").apply { writeText("keep me") }
    val link = File(root, "link.txt")
    val symlinkCreated = runCatching { Files.createSymbolicLink(link.toPath(), target.toPath()); true }.getOrDefault(false)
    val missing = File(root, "missing.pdf")

    val trash = OsTrash(log = {})
    val inputs = buildList {
      add(indexedOf(10, regular))
      add(indexedOf(11, dir))
      if (symlinkCreated) add(indexedOf(12, link))
      add(indexedOf(13, missing))
    }
    val outcome = trash.deletePermanently(inputs)

    // Only the regular file is deleted
    assertEquals(listOf(10L), outcome.trashedIds)
    assertEquals(640L, outcome.trashedBytes)
    assertFalse(regular.exists(), "Regular file should be permanently deleted")

    // Directory is refused and untouched
    assertTrue(dir.isDirectory, "Directory must NEVER be deleted permanently")
    assertTrue(dir.absolutePath in outcome.failedPaths)

    // Symlink and its target are both refused and untouched
    if (symlinkCreated) {
      assertTrue(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS), "Symlink must NEVER be deleted permanently")
      assertTrue(target.exists(), "Symlink target must NEVER be deleted")
      assertTrue(link.absolutePath in outcome.failedPaths)
    }

    // Missing file is reported cleanly in failedPaths/errors
    assertTrue(missing.absolutePath in outcome.failedPaths)
    assertTrue(outcome.errors[missing.absolutePath]?.contains("no longer exists") == true)
  }
}
