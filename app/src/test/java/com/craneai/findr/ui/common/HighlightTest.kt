package com.craneai.findr.ui.common

import com.craneai.findr.core.HighlightMarkers
import org.junit.Assert.assertEquals
import org.junit.Test

class HighlightTest {
  private val o = HighlightMarkers.OPEN
  private val c = HighlightMarkers.CLOSE

  @Test fun splitsMatchedRuns() {
    val runs = parseSnippet("pay ${o}school${c} fees")
    assertEquals(listOf(SnippetRun("pay ", false), SnippetRun("school", true), SnippetRun(" fees", false)), runs)
  }

  @Test fun plainTextHasNoMarkers() {
    assertEquals("pay school fees", plainSnippet("pay ${o}school${c} fees"))
  }

  @Test fun toleratesUnbalancedMarkers() {
    assertEquals("a b c", plainSnippet("a ${o}b c"))
    assertEquals("a b c", plainSnippet("a b${c} c"))
  }

  @Test fun noMarkersIsOneRun() {
    assertEquals(listOf(SnippetRun("hello", false)), parseSnippet("hello"))
  }

  @Test fun emptyIsEmpty() {
    assertEquals(emptyList<SnippetRun>(), parseSnippet(""))
  }

  @Test fun semanticOnlyRussianGuillemetsAreNotHighlightedOrStripped() {
    val s = "Договор аренды ООО «Ромашка»"
    assertEquals(listOf(SnippetRun(s, false)), parseSnippet(s))
    assertEquals(s, plainSnippet(s))
  }

  @Test fun controlCharMarkersPreserveLiteralRussianAndFrenchGuillemets() {
    val s = "ООО «${o}Ромашка${c}» - «${o}contrat${c}»"
    assertEquals(
      listOf(
        SnippetRun("ООО «", false),
        SnippetRun("Ромашка", true),
        SnippetRun("» - «", false),
        SnippetRun("contrat", true),
        SnippetRun("»", false),
      ),
      parseSnippet(s),
    )
    assertEquals("ООО «Ромашка» - «contrat»", plainSnippet(s))
  }
}
