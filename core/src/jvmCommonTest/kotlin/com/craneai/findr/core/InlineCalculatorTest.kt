package com.craneai.findr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class InlineCalculatorTest {
  @Test fun plainNumbersDatesAndWordsNeverTrigger() {
    for (q in listOf("", " ", "2026", "481", "0772123456", "-42", "3.14", "1,200", "2026-11-30", "12/03/2026", "receipt", "pi", "e", "2 + 2 receipt")) {
      assertNull("Query \"$q\" should not trigger calculator", InlineCalculator.evaluate(q))
    }
  }

  @Test fun arithmeticPrecedenceCommasAndPercentages() {
    val mult = InlineCalculator.evaluate("1,450 * 3,700")
    assertNotNull(mult)
    assertEquals("5,365,000", mult!!.formatted)
    assertEquals("5365000", mult.copyValue)

    val pctOf = InlineCalculator.evaluate("18% of 450000")
    assertNotNull(pctOf)
    assertEquals("81,000", pctOf!!.formatted)
    assertEquals("81000", pctOf.copyValue)

    val addPct = InlineCalculator.evaluate("200 + 18%")
    assertNotNull(addPct)
    assertEquals("236", addPct!!.formatted)
    assertEquals("236", addPct.copyValue)

    val subPct = InlineCalculator.evaluate("500 - 15%")
    assertNotNull(subPct)
    assertEquals("425", subPct!!.formatted)
    assertEquals("425", subPct.copyValue)

    val parensPow = InlineCalculator.evaluate("(2 + 3) * 4^2")
    assertNotNull(parensPow)
    assertEquals("80", parensPow!!.formatted)

    val fpClean = InlineCalculator.evaluate("0.1 + 0.2")
    assertNotNull(fpClean)
    assertEquals("0.3", fpClean!!.formatted)
  }

  @Test fun functionsAndConstants() {
    assertEquals("12", InlineCalculator.evaluate("sqrt(144)")?.formatted)
    assertEquals("42", InlineCalculator.evaluate("abs(-42)")?.formatted)
    assertEquals("2", InlineCalculator.evaluate("log(100)")?.formatted)
    assertEquals("1", InlineCalculator.evaluate("ln(e)")?.formatted)
    assertEquals("0", InlineCalculator.evaluate("sin(0)")?.formatted)
    assertEquals("1", InlineCalculator.evaluate("cos(0)")?.formatted)
    assertEquals("6.283185", InlineCalculator.evaluate("2 * pi")?.formatted)
  }

  @Test fun unitTemperatureAndDataConversions() {
    val kmMi = InlineCalculator.evaluate("100 km to miles")
    assertNotNull(kmMi)
    assertEquals("62.14 mi", kmMi!!.formatted)
    assertEquals("62.14 mi", kmMi.copyValue)

    val cToF = InlineCalculator.evaluate("28 C in F")
    assertNotNull(cToF)
    assertEquals("82.4 °F", cToF!!.formatted)
    assertEquals("82.4 °F", cToF.copyValue)

    val fToC = InlineCalculator.evaluate("32 F to C")
    assertNotNull(fToC)
    assertEquals("0 °C", fToC!!.formatted)

    val cToK = InlineCalculator.evaluate("0 C to K")
    assertNotNull(cToK)
    assertEquals("273.15 K", cToK!!.formatted)

    val gbToMb = InlineCalculator.evaluate("2.5 GB to MB")
    assertNotNull(gbToMb)
    assertEquals("2,500 MB", gbToMb!!.formatted)
    assertEquals("2500 MB", gbToMb.copyValue)
    assertEquals("2,560 MiB (1024)", gbToMb.detail)

    val kgToLb = InlineCalculator.evaluate("10 kg to lb")
    assertNotNull(kgToLb)
    assertEquals("22.05 lb", kgToLb!!.formatted)

    val lToGal = InlineCalculator.evaluate("10 L to gal")
    assertNotNull(lToGal)
    assertEquals("2.64 gal", lToGal!!.formatted)
  }

  @Test fun malformedOverflowAndCrossFamilyReturnNullSafely() {
    for (bad in listOf("1 / 0", "sqrt(-9)", "log(0)", "ln(-1)", "10^999", "((1+2)", "10 kg to km", "10 km to km", "5 + * 3", "foo(4)")) {
      assertNull("Bad input \"$bad\" must safely return null", InlineCalculator.evaluate(bad))
    }
  }
}
