package trawl.desktop

import java.nio.file.Files
import java.nio.file.Path

enum class CodeProjects(val id: String) {
  DOCUMENTS_ONLY("documents_only"), EVERYTHING("everything"), SKIP("skip");

  companion object { fun of(id: String?) = entries.firstOrNull { it.id == id } ?: DOCUMENTS_ONLY }
}

object ProjectFolders {
  fun isProject(dir: Path): Boolean = Files.isDirectory(dir.resolve(".git"))

  fun insideProject(dir: Path): Boolean {
    var current: Path? = dir.toAbsolutePath().normalize()
    while (current != null) {
      if (isProject(current)) return true
      current = current.parent
    }
    return false
  }
}
