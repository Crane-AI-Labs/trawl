package com.craneai.findr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileKindFilterTest {
  @Test fun parsesCanonicalNamesAndAliasesCaseInsensitively() {
    val cases = listOf(
      FileKindFilter.ALL to listOf("all", "ALL", "  all  ", "any", "file", "files"),
      FileKindFilter.PHOTOS to listOf("photo", "photos", "PHOTO", "img", "imgs", "image", "images", "pic", "pics", "picture", "pictures"),
      FileKindFilter.SCREENSHOTS to listOf("screenshot", "screenshots", "screen", "screens", "capture", "captures"),
      FileKindFilter.DOCUMENTS to listOf("doc", "docs", "document", "documents", "pdf", "pdfs", "text", "texts"),
      FileKindFilter.VIDEOS to listOf("video", "videos", "vid", "vids", "movie", "movies", "clip", "clips"),
      FileKindFilter.AUDIO to listOf("audio", "audios", "recording", "recordings", "voice", "voices", "sound", "sounds", "music"),
      FileKindFilter.APPS to listOf("app", "apps", "application", "applications", "program", "programs"),
    )
    for ((expected, inputs) in cases) {
      for (raw in inputs) {
        assertEquals("Failed to parse '$raw' as $expected", expected, FileKindFilter.parse(raw))
      }
    }
    for (bad in listOf(null, "", "   ", "spreadsheet", "unknown", "invoice")) {
      assertNull("Expected null for '$bad'", FileKindFilter.parse(bad))
    }
  }

  @Test fun convertsToAndFromKindFilterCleanly() {
    assertEquals(KindFilter.ALL, FileKindFilter.ALL.toKindFilter())
    assertEquals(KindFilter.PHOTOS, FileKindFilter.PHOTOS.toKindFilter())
    assertEquals(KindFilter.SCREENSHOTS, FileKindFilter.SCREENSHOTS.toKindFilter())
    assertEquals(KindFilter.DOCUMENTS, FileKindFilter.DOCUMENTS.toKindFilter())
    assertEquals(KindFilter.VIDEOS, FileKindFilter.VIDEOS.toKindFilter())
    assertEquals(KindFilter.AUDIO, FileKindFilter.AUDIO.toKindFilter())
    assertNull(FileKindFilter.APPS.toKindFilter())
    assertTrue(FileKindFilter.APPS.isApps)
    assertFalse(FileKindFilter.PHOTOS.isApps)

    for (kf in KindFilter.entries) {
      val mapped = FileKindFilter.fromKindFilter(kf)
      assertEquals(kf, mapped.toKindFilter())
      assertEquals(mapped, FileKindFilter.parse(mapped.wireKey))
    }
  }
}
