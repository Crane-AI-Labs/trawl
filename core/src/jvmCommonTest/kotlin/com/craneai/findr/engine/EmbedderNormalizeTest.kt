package com.craneai.findr.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class EmbedderNormalizeTest {
  @Test fun stripsArabicHarakatAndTatweelForEmbedding() {
    val vocalized = "تَقْرِيرُ تَحَالِيلَ الطِّبِّيَّةِ للـمَرِيضِ"
    val expected = "تقرير تحاليل الطبية للمريض"
    assertEquals(expected, Embedder.normalizeForEmbedding(vocalized))
  }

  @Test fun stripsHebrewNiqqudForEmbedding() {
    val pointed = "שָׁלוֹם עוֹלָם בְּדִיקַת דָּם"
    val expected = "שלום עולם בדיקת דם"
    assertEquals(expected, Embedder.normalizeForEmbedding(pointed))
  }

  @Test fun returnsOriginalInstanceForCleanScripts() {
    for (sample in listOf("October rent receipt", "東京ホテル予約", "Risiti ya malipo", "Кириллица ёлка")) {
      assertSame(sample, Embedder.normalizeForEmbedding(sample))
    }
  }
}
