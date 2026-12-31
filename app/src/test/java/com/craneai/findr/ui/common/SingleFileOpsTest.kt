package com.craneai.findr.ui.common

import com.craneai.findr.clean.SafeTrashHelper
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SingleFileOpsTest {
  @Test
  fun resolveDestinationDirSupportsPrimaryHomeAndSdCardCyrillicFolders() {
    val primaryRoot = File("/storage/emulated/0")

    val p = SingleFileOps.resolveDestinationDir("primary:Download/Чеки", primaryRoot)
    assertNotNull(p)
    assertEquals(File("/storage/emulated/0/Download/Чеки").path, p!!.first.path)
    assertEquals("Download/Чеки", p.second)

    val h = SingleFileOps.resolveDestinationDir("home:Книги", primaryRoot)
    assertNotNull(h)
    assertEquals(File("/storage/emulated/0/Documents/Книги").path, h!!.first.path)
    assertEquals("Documents/Книги", h.second)

    val sd = SingleFileOps.resolveDestinationDir("9016-4EF8:пробная", primaryRoot)
    assertNotNull(sd)
    assertEquals(File("/storage/9016-4EF8/пробная").path, sd!!.first.path)
    assertEquals("пробная", sd.second)

    assertNull(SingleFileOps.resolveDestinationDir("primary:", primaryRoot))
    assertNull(SingleFileOps.resolveDestinationDir("9016-4EF8:", primaryRoot))
    assertNull(SingleFileOps.resolveDestinationDir("9016-4EF8:../secret", primaryRoot))
  }

  @Test
  fun uniqueTargetFileNeverOverwritesExistingFiles() {
    val dir = Files.createTempDirectory("trawl-unique-target").toFile()
    try {
      val first = SingleFileOps.uniqueTargetFile(dir, "голос.m4a")
      assertEquals("голос.m4a", first.name)
      first.writeText("one")

      val second = SingleFileOps.uniqueTargetFile(dir, "голос.m4a")
      assertEquals("голос (1).m4a", second.name)
      second.writeText("two")

      val third = SingleFileOps.uniqueTargetFile(dir, "голос.m4a")
      assertEquals("голос (2).m4a", third.name)
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun mediaTrashUriMapsGenericCrawlerUrisForPhotosVideosAndAudioIncludingSdCards() {
    val sdAudio = IndexedFile(1L, "content://media/9016-4ef8/file/42", "пробная/", "Голос.m4a", FileKind.AUDIO, "audio/mp4", 1024L, 1L)
    assertEquals("content://media/9016-4ef8/audio/media/42", SafeTrashHelper.mediaTrashUriStringFor(sdAudio))

    val img = IndexedFile(2L, "content://media/external_primary/file/99", "DCIM/", "IMG.jpg", FileKind.IMAGE, "image/jpeg", 2048L, 1L)
    assertEquals("content://media/external_primary/images/media/99", SafeTrashHelper.mediaTrashUriStringFor(img))

    val vid = IndexedFile(3L, "content://media/external_primary/file/77", "Movies/", "clip.mp4", FileKind.VIDEO, "video/mp4", 4096L, 1L)
    assertEquals("content://media/external_primary/video/media/77", SafeTrashHelper.mediaTrashUriStringFor(vid))

    val doc = IndexedFile(4L, "content://media/9016-4ef8/file/55", "пробная/", "ыы.txt", FileKind.DOCUMENT, "text/plain", 128L, 1L)
    assertNull(SafeTrashHelper.mediaTrashUriStringFor(doc))
  }
}
