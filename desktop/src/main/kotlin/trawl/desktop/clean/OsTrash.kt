package trawl.desktop.clean

import com.craneai.findr.core.IndexedFile
import java.awt.Desktop
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.TimeUnit
import trawl.desktop.Os
import trawl.desktop.Platform
import trawl.desktop.rethrowIfCancellationOrFatal

/**
 * OS Trash mover (safe default) plus explicit opt-in permanent file deleter for Clean & Organize.
 *
 * HARD INVARIANTS:
 *  - [moveToTrash] NEVER calls permanent deletion (`File.delete()` / `Files.delete()`). Every file goes strictly to
 *    the OS Trash / Recycle Bin (`Desktop.moveToTrash` on macOS/Windows, `gio trash` / `trash-put` on Linux).
 *  - [deletePermanently] is ONLY called when the user explicitly checks the opt-in confirmation checkbox, requires
 *    `Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)`, and refuses directories and symbolic links.
 *  - Any per-file failure is recorded in [TrashOutcome.failedPaths] and [TrashOutcome.errors] (never silently swallowed)
 *    so only actually-removed file IDs are dropped from `IndexStore`.
 */
class OsTrash(
  private val mover: (File) -> Result<Unit> = ::defaultMoveToOsTrash,
  private val permanentDeleter: (File) -> Result<Unit> = ::defaultDeletePermanently,
  private val log: (String) -> Unit = { System.err.println("[trawl-clean] $it") },
) {
  fun moveToTrash(files: List<IndexedFile>): TrashOutcome =
    executeRemoval(files, actionName = "moveToTrash", fallbackMsg = "Could not move file to Trash", op = mover)

  /** Explicitly requested permanent deletion: regular non-symlink files only; refuses directories and symlinks. */
  fun deletePermanently(files: List<IndexedFile>): TrashOutcome =
    executeRemoval(files, actionName = "deletePermanently", fallbackMsg = "Could not permanently delete file", op = permanentDeleter)

  private fun executeRemoval(
    files: List<IndexedFile>,
    actionName: String,
    fallbackMsg: String,
    op: (File) -> Result<Unit>,
  ): TrashOutcome {
    val trashedIds = ArrayList<Long>(files.size)
    var trashedBytes = 0L
    val failedPaths = ArrayList<String>()
    val errors = LinkedHashMap<String, String>()

    for (f in files) {
      val path = SmartKeepRanker.pathOf(f)
      val disk = File(path)
      val res = try {
        op(disk)
      } catch (t: Throwable) {
        Result.failure(t)
      }
      if (res.isSuccess) {
        trashedIds += f.id
        trashedBytes += f.sizeBytes.coerceAtLeast(0L)
      } else {
        val cause = res.exceptionOrNull()
        val msg = cause?.message?.takeIf { it.isNotBlank() } ?: cause?.javaClass?.simpleName ?: fallbackMsg
        failedPaths += path
        errors[path] = msg
        log("$actionName failed for id=${f.id}: $msg")
      }
    }
    return TrashOutcome(
      trashedIds = trashedIds,
      trashedBytes = trashedBytes,
      failedPaths = failedPaths,
      errors = errors,
    )
  }

  companion object {
    private const val LINUX_TRASH_TIMEOUT_SEC = 10L

    /** Permanently deletes a single regular non-symlink file; refuses directories, symlinks, and missing paths. */
    fun defaultDeletePermanently(file: File): Result<Unit> {
      val path = file.toPath()
      if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
        return Result.failure(FileNotFoundException("File no longer exists on disk: ${file.name}"))
      }
      if (Files.isSymbolicLink(path)) {
        return Result.failure(IOException("Refusing to permanently delete symbolic link: ${file.name}"))
      }
      if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
        return Result.failure(IOException("Refusing to permanently delete directory or special file: ${file.name}"))
      }
      return try {
        Files.delete(path)
        Result.success(Unit)
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        Result.failure(IOException(trawl.desktop.UserErrorMapper.toUserMessage(t, "clean_delete_permanent_failed"), t))
      }
    }

    fun defaultMoveToOsTrash(file: File): Result<Unit> {
      if (!file.exists()) {
        return Result.failure(FileNotFoundException("File no longer exists on disk: ${file.name}"))
      }
      if (Desktop.isDesktopSupported()) {
        val desktop = Desktop.getDesktop()
        if (desktop.isSupported(Desktop.Action.MOVE_TO_TRASH)) {
          val moved = try {
            desktop.moveToTrash(file)
          } catch (t: Throwable) {
            t.rethrowIfCancellationOrFatal()
            return Result.failure(IOException(trawl.desktop.UserErrorMapper.toUserMessage(t, "clean_trash_failed"), t))
          }
          if (moved) return Result.success(Unit)
          if (Platform.os != Os.LINUX) {
            return Result.failure(IOException("OS Trash refused to move ${file.name}"))
          }
        }
      }
      if (Platform.os == Os.LINUX) {
        return linuxTrashFallback(file)
      }
      return Result.failure(IOException("OS Trash is unavailable on this system for ${file.name}"))
    }

    private fun linuxTrashFallback(file: File): Result<Unit> {
      val commands = listOf(
        listOf("gio", "trash", "--", file.absolutePath),
        listOf("trash-put", "--", file.absolutePath),
      )
      var lastError: String? = null
      for (cmd in commands) {
        try {
          val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
          val out = proc.inputStream.bufferedReader().readText().trim()
          val finished = proc.waitFor(LINUX_TRASH_TIMEOUT_SEC, TimeUnit.SECONDS)
          if (!finished) {
            proc.destroyForcibly()
            lastError = "${cmd[0]} timed out"
            continue
          }
          if (proc.exitValue() == 0 && !file.exists()) return Result.success(Unit)
          lastError = "${cmd[0]} exited ${proc.exitValue()}${if (out.isNotEmpty()) ": $out" else ""}"
        } catch (t: Throwable) {
          lastError = "${cmd[0]} unavailable (${t.javaClass.simpleName})"
        }
      }
      return Result.failure(IOException("Linux OS Trash failed for ${file.name}: ${lastError ?: "no trash command found"}"))
    }
  }
}
