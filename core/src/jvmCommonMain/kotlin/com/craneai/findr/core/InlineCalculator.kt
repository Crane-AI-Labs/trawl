package com.craneai.findr.core

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.PI
import kotlin.math.E
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Result of an inline offline math calculation or unit conversion. */
data class CalcResult(
  val expression: String,
  val formatted: String,
  val copyValue: String,
  val detail: String? = null,
)

/**
 * Pure-Kotlin, zero-dependency, 100% offline inline calculator & unit converter (< 0.1 ms).
 *
 * Strictly non-hijacking: returns `null` for plain numbers (`2026`, `481`, `0772123456`),
 * calendar dates (`2026-11-30`, `12/03/2026`), or normal words. Only triggers on real math
 * expressions (operators, functions, percentages) or recognized unit/temperature/data conversions.
 * Never throws on malformed or overflowing input.
 */
object InlineCalculator {
  private const val MAX_INPUT_LEN = 160
  private const val MAX_DEPTH = 48

  private val ISO_DATE_RE = Regex("^\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}$")
  private val SLASH_DATE_RE = Regex("^\\d{1,2}/\\d{1,2}/\\d{2,4}$")
  private val PCT_OF_RE = Regex(
    "^\\s*([+-]?(?:\\d{1,3}(?:,\\d{3})*|\\d+)(?:\\.\\d+)?)\\s*%\\s+of\\s+(.+?)\\s*$",
    RegexOption.IGNORE_CASE,
  )
  private val UNIT_CONV_RE = Regex(
    "^\\s*(.+?)\\s*(°?[A-Za-z]+)\\s+(?:to|in|->|=)\\s+(°?[A-Za-z]+)\\s*$",
    RegexOption.IGNORE_CASE,
  )
  private val THOUSANDS_COMMA_RE = Regex("(?<=\\d),(?=\\d{3}(?:\\D|$))")

  fun evaluate(rawQuery: String): CalcResult? {
    val trimmed = rawQuery.trim()
    if (trimmed.length < 2 || trimmed.length > MAX_INPUT_LEN) return null
    if (ISO_DATE_RE.matches(trimmed) || SLASH_DATE_RE.matches(trimmed)) return null

    // 1. Unit / Temperature / Data conversion (e.g. "100 km to miles", "28 C in F", "2.5 GB to MB")
    tryUnitConversion(trimmed)?.let { return it }

    // 2. Percentage-of idiom (e.g. "18% of 450000")
    tryPercentOf(trimmed)?.let { return it }

    // 3. General safe recursive-descent math (e.g. "1,450 * 3,700", "200 + 18%", "sqrt(144) + 5^2")
    return tryMath(trimmed)
  }

  private fun normalizeMath(raw: String): String {
    var s = raw
      .replace('×', '*')
      .replace('÷', '/')
      .replace('−', '-')
      .replace('–', '-')
      .replace("π", "pi")
    // Strip valid thousands-separator commas (e.g. 1,450,000 -> 1450000) without swallowing stray commas
    var prev: String
    do {
      prev = s
      s = THOUSANDS_COMMA_RE.replace(s, "")
    } while (s != prev)
    return s.trim()
  }

  private fun tryPercentOf(trimmed: String): CalcResult? {
    val m = PCT_OF_RE.matchEntire(trimmed) ?: return null
    val pct = normalizeMath(m.groupValues[1]).toDoubleOrNull() ?: return null
    val rhsText = normalizeMath(m.groupValues[2])
    val base = evalNumericExpr(rhsText, requireComputation = false) ?: return null
    val result = (pct / 100.0) * base
    if (!result.isFinite()) return null
    val expr = "${formatNumber(pct, maxDecimals = 4)}% of ${formatNumber(base, maxDecimals = 4)}"
    return CalcResult(
      expression = expr,
      formatted = formatNumber(result, maxDecimals = 6),
      copyValue = formatCopyNumber(result, maxDecimals = 6),
    )
  }

  private fun tryMath(trimmed: String): CalcResult? {
    val normalized = normalizeMath(trimmed)
    val value = evalNumericExpr(normalized, requireComputation = true) ?: return null
    if (!value.isFinite()) return null
    val prettyExpr = trimmed
      .replace('*', '×')
      .replace('/', '÷')
    return CalcResult(
      expression = prettyExpr,
      formatted = formatNumber(value, maxDecimals = 6),
      copyValue = formatCopyNumber(value, maxDecimals = 6),
    )
  }

  // ---- Unit Conversion --------------------------------------------------------------------------

  private enum class UnitFamily { LENGTH, WEIGHT, VOLUME, DATA, TEMP }

  private data class UnitDef(
    val family: UnitFamily,
    val symbol: String,
    /** Factor to convert 1 unit -> family base (meter, gram, liter, byte); unused for TEMP. */
    val toBase: Double,
    val isBinaryData: Boolean = false,
  )

  private fun resolveUnit(raw: String): UnitDef? = when (raw.trim().lowercase(Locale.US)) {
    // Length (base: meter)
    "mm", "millimeter", "millimeters", "millimetre", "millimetres" -> UnitDef(UnitFamily.LENGTH, "mm", 0.001)
    "cm", "centimeter", "centimeters", "centimetre", "centimetres" -> UnitDef(UnitFamily.LENGTH, "cm", 0.01)
    "m", "meter", "meters", "metre", "metres" -> UnitDef(UnitFamily.LENGTH, "m", 1.0)
    "km", "kilometer", "kilometers", "kilometre", "kilometres" -> UnitDef(UnitFamily.LENGTH, "km", 1000.0)
    "in", "inch", "inches" -> UnitDef(UnitFamily.LENGTH, "in", 0.0254)
    "ft", "foot", "feet" -> UnitDef(UnitFamily.LENGTH, "ft", 0.3048)
    "yd", "yard", "yards" -> UnitDef(UnitFamily.LENGTH, "yd", 0.9144)
    "mi", "mile", "miles" -> UnitDef(UnitFamily.LENGTH, "mi", 1609.344)

    // Weight (base: gram)
    "mg", "milligram", "milligrams" -> UnitDef(UnitFamily.WEIGHT, "mg", 0.001)
    "g", "gram", "grams" -> UnitDef(UnitFamily.WEIGHT, "g", 1.0)
    "kg", "kilogram", "kilograms", "kilo", "kilos" -> UnitDef(UnitFamily.WEIGHT, "kg", 1000.0)
    "oz", "ounce", "ounces" -> UnitDef(UnitFamily.WEIGHT, "oz", 28.349523125)
    "lb", "lbs", "pound", "pounds" -> UnitDef(UnitFamily.WEIGHT, "lb", 453.59237)
    "t", "tonne", "tonnes" -> UnitDef(UnitFamily.WEIGHT, "t", 1_000_000.0)

    // Volume (base: liter)
    "ml", "milliliter", "milliliters", "millilitre", "millilitres" -> UnitDef(UnitFamily.VOLUME, "mL", 0.001)
    "l", "liter", "liters", "litre", "litres" -> UnitDef(UnitFamily.VOLUME, "L", 1.0)
    "gal", "gallon", "gallons" -> UnitDef(UnitFamily.VOLUME, "gal", 3.785411784)
    "pt", "pint", "pints" -> UnitDef(UnitFamily.VOLUME, "pt", 0.473176473)
    "cup", "cups" -> UnitDef(UnitFamily.VOLUME, "cup", 0.2365882365)
    "floz" -> UnitDef(UnitFamily.VOLUME, "fl oz", 0.0295735295625)

    // Data (SI decimal base: byte, plus IEC binary KiB/MiB/GiB/TiB)
    "b", "byte", "bytes" -> UnitDef(UnitFamily.DATA, "B", 1.0)
    "kb", "kilobyte", "kilobytes" -> UnitDef(UnitFamily.DATA, "KB", 1_000.0)
    "mb", "megabyte", "megabytes" -> UnitDef(UnitFamily.DATA, "MB", 1_000_000.0)
    "gb", "gigabyte", "gigabytes" -> UnitDef(UnitFamily.DATA, "GB", 1_000_000_000.0)
    "tb", "terabyte", "terabytes" -> UnitDef(UnitFamily.DATA, "TB", 1_000_000_000_000.0)
    "kib" -> UnitDef(UnitFamily.DATA, "KiB", 1024.0, isBinaryData = true)
    "mib" -> UnitDef(UnitFamily.DATA, "MiB", 1024.0 * 1024.0, isBinaryData = true)
    "gib" -> UnitDef(UnitFamily.DATA, "GiB", 1024.0 * 1024.0 * 1024.0, isBinaryData = true)
    "tib" -> UnitDef(UnitFamily.DATA, "TiB", 1024.0 * 1024.0 * 1024.0 * 1024.0, isBinaryData = true)

    // Temperature
    "c", "°c", "celsius", "centigrade" -> UnitDef(UnitFamily.TEMP, "°C", 0.0)
    "f", "°f", "fahrenheit" -> UnitDef(UnitFamily.TEMP, "°F", 0.0)
    "k", "kelvin" -> UnitDef(UnitFamily.TEMP, "K", 0.0)
    else -> null
  }

  private fun tryUnitConversion(trimmed: String): CalcResult? {
    val m = UNIT_CONV_RE.matchEntire(trimmed) ?: return null
    val lhsRaw = normalizeMath(m.groupValues[1])
    val from = resolveUnit(m.groupValues[2]) ?: return null
    val to = resolveUnit(m.groupValues[3]) ?: return null
    if (from.family != to.family || from.symbol == to.symbol) return null

    val amount = evalNumericExpr(lhsRaw, requireComputation = false) ?: return null
    if (!amount.isFinite()) return null

    val converted = when (from.family) {
      UnitFamily.TEMP -> convertTemp(amount, from.symbol, to.symbol)
      else -> (amount * from.toBase) / to.toBase
    } ?: return null
    if (!converted.isFinite()) return null

    val decimals = when (from.family) {
      UnitFamily.TEMP -> 2
      UnitFamily.DATA -> 4
      else -> 2
    }
    val formattedVal = formatNumber(converted, maxDecimals = decimals)
    val copyVal = "${formatCopyNumber(converted, maxDecimals = decimals)} ${to.symbol}"
    val display = "$formattedVal ${to.symbol}"
    val detail = if (from.family == UnitFamily.DATA && !from.isBinaryData && !to.isBinaryData && from.symbol != "B" && to.symbol != "B") {
      // Also surface exact binary (1024-based) value when converting between KB/MB/GB/TB
      val fromBin = binaryBytesFor(from.symbol)
      val toBin = binaryBytesFor(to.symbol)
      if (fromBin != null && toBin != null) {
        val binConverted = (amount * fromBin) / toBin
        val binSym = to.symbol.replace("B", "iB")
        "${formatNumber(binConverted, maxDecimals = 2)} $binSym (1024)"
      } else null
    } else null

    return CalcResult(
      expression = "${formatNumber(amount, maxDecimals = 4)} ${from.symbol} → ${to.symbol}",
      formatted = display,
      copyValue = copyVal,
      detail = detail,
    )
  }

  private fun binaryBytesFor(siSymbol: String): Double? = when (siSymbol) {
    "KB" -> 1024.0
    "MB" -> 1024.0 * 1024.0
    "GB" -> 1024.0 * 1024.0 * 1024.0
    "TB" -> 1024.0 * 1024.0 * 1024.0 * 1024.0
    else -> null
  }

  private fun convertTemp(value: Double, from: String, to: String): Double? {
    val celsius = when (from) {
      "°C" -> value
      "°F" -> (value - 32.0) * 5.0 / 9.0
      "K" -> value - 273.15
      else -> return null
    }
    return when (to) {
      "°C" -> celsius
      "°F" -> celsius * 9.0 / 5.0 + 32.0
      "K" -> celsius + 273.15
      else -> null
    }
  }

  // ---- Safe Recursive-Descent Parser ------------------------------------------------------------

  private fun evalNumericExpr(input: String, requireComputation: Boolean): Double? {
    val tokens = tokenize(input) ?: return null
    if (tokens.isEmpty()) return null
    val parser = Parser(tokens)
    val value = parser.parseExpression(depth = 0) ?: return null
    if (!parser.isAtEnd()) return null
    if (requireComputation && !parser.sawComputation) return null
    return value.takeIf { it.isFinite() }
  }

  private sealed interface Token {
    data class Num(val value: Double) : Token
    data class Ident(val name: String) : Token
    data class Op(val ch: Char) : Token
    data object LParen : Token
    data object RParen : Token
  }

  private fun tokenize(s: String): List<Token>? {
    val out = ArrayList<Token>(16)
    var i = 0
    val n = s.length
    while (i < n) {
      val c = s[i]
      when {
        c.isWhitespace() -> i++
        c.isDigit() || (c == '.' && i + 1 < n && s[i + 1].isDigit()) -> {
          val start = i
          var dots = 0
          while (i < n && (s[i].isDigit() || s[i] == '.')) {
            if (s[i] == '.') {
              dots++
              if (dots > 1) return null
            }
            i++
          }
          val num = s.substring(start, i).toDoubleOrNull() ?: return null
          out += Token.Num(num)
        }
        c.isLetter() -> {
          val start = i
          while (i < n && s[i].isLetter()) i++
          out += Token.Ident(s.substring(start, i).lowercase(Locale.US))
        }
        c == '+' || c == '-' || c == '*' || c == '/' || c == '%' || c == '^' -> {
          out += Token.Op(c)
          i++
        }
        c == '(' -> {
          out += Token.LParen
          i++
        }
        c == ')' -> {
          out += Token.RParen
          i++
        }
        else -> return null
      }
    }
    return out
  }

  private class Parser(private val tokens: List<Token>) {
    private var pos = 0
    var sawComputation = false
      private set

    fun isAtEnd(): Boolean = pos >= tokens.size
    private fun peek(): Token? = tokens.getOrNull(pos)
    private fun peekAt(offset: Int): Token? = tokens.getOrNull(pos + offset)
    private fun next(): Token? = tokens.getOrNull(pos++)

    fun parseExpression(depth: Int): Double? {
      if (depth > MAX_DEPTH) return null
      var left = parseTerm(depth + 1) ?: return null
      while (true) {
        val op = (peek() as? Token.Op)?.ch ?: break
        if (op != '+' && op != '-') break
        next()
        sawComputation = true
        // Support natural percentage addition/subtraction: "200 + 18%" -> 236, "500 - 15%" -> 425
        val pctNum = peek() as? Token.Num
        val nextTok = peekAt(1)
        if (pctNum != null && nextTok == Token.Op('%') && !isBinaryContinuation(peekAt(2))) {
          next() // number
          next() // '%'
          val delta = left * (pctNum.value / 100.0)
          left = if (op == '+') left + delta else left - delta
        } else {
          val right = parseTerm(depth + 1) ?: return null
          left = if (op == '+') left + right else left - right
        }
        if (!left.isFinite()) return null
      }
      return left
    }

    private fun isBinaryContinuation(tok: Token?): Boolean =
      tok is Token.Op && (tok.ch == '*' || tok.ch == '/' || tok.ch == '^' || tok.ch == '%')

    private fun parseTerm(depth: Int): Double? {
      if (depth > MAX_DEPTH) return null
      var left = parsePower(depth + 1) ?: return null
      while (true) {
        val tok = peek()
        when {
          tok is Token.Op && (tok.ch == '*' || tok.ch == '/' || tok.ch == '%') -> {
            // If '%' is NOT followed by a value-starter, treat it as postfix percent (handled in parsePostfix), not modulo!
            if (tok.ch == '%' && !startsPrimary(peekAt(1))) break
            next()
            sawComputation = true
            val right = parsePower(depth + 1) ?: return null
            left = when (tok.ch) {
              '*' -> left * right
              '/' -> {
                if (right == 0.0) return null
                left / right
              }
              '%' -> {
                if (right == 0.0) return null
                left % right
              }
              else -> return null
            }
            if (!left.isFinite()) return null
          }
          // Implicit multiplication: e.g. "2(3+4)" or "2pi"
          tok is Token.LParen || tok is Token.Ident -> {
            sawComputation = true
            val right = parsePower(depth + 1) ?: return null
            left *= right
            if (!left.isFinite()) return null
          }
          else -> break
        }
      }
      return left
    }

    private fun startsPrimary(tok: Token?): Boolean = when (tok) {
      is Token.Num, is Token.Ident, Token.LParen -> true
      is Token.Op -> tok.ch == '+' || tok.ch == '-'
      else -> false
    }

    private fun parsePower(depth: Int): Double? {
      if (depth > MAX_DEPTH) return null
      val base = parseUnary(depth + 1) ?: return null
      if (peek() == Token.Op('^')) {
        next()
        sawComputation = true
        val exp = parsePower(depth + 1) ?: return null
        val res = base.pow(exp)
        return res.takeIf { it.isFinite() }
      }
      return base
    }

    private fun parseUnary(depth: Int): Double? {
      if (depth > MAX_DEPTH) return null
      val op = (peek() as? Token.Op)?.ch
      if (op == '+' || op == '-') {
        next()
        val inner = parseUnary(depth + 1) ?: return null
        return if (op == '-') -inner else inner
      }
      return parsePostfix(depth + 1)
    }

    private fun parsePostfix(depth: Int): Double? {
      if (depth > MAX_DEPTH) return null
      var value = parsePrimary(depth + 1) ?: return null
      while (peek() == Token.Op('%') && !startsPrimary(peekAt(1))) {
        next()
        sawComputation = true
        value /= 100.0
      }
      return value
    }

    private fun parsePrimary(depth: Int): Double? {
      if (depth > MAX_DEPTH) return null
      return when (val tok = next()) {
        is Token.Num -> tok.value
        is Token.Ident -> {
          if (peek() == Token.LParen) {
            next() // '('
            sawComputation = true
            val arg = parseExpression(depth + 1) ?: return null
            if (next() != Token.RParen) return null
            applyFunction(tok.name, arg)
          } else {
            when (tok.name) {
              "pi" -> PI
              "e" -> E
              else -> null
            }
          }
        }
        Token.LParen -> {
          val inner = parseExpression(depth + 1) ?: return null
          if (next() != Token.RParen) return null
          inner
        }
        else -> null
      }
    }

    private fun applyFunction(name: String, arg: Double): Double? {
      val result = when (name) {
        "sqrt" -> if (arg < 0.0) return null else sqrt(arg)
        "abs" -> abs(arg)
        "sin" -> sin(arg)
        "cos" -> cos(arg)
        "tan" -> tan(arg)
        "log" -> if (arg <= 0.0) return null else log10(arg)
        "ln" -> if (arg <= 0.0) return null else ln(arg)
        else -> return null
      }
      return result.takeIf { it.isFinite() }
    }
  }

  // ---- Number Formatting ------------------------------------------------------------------------

  private fun cleanDecimal(value: Double, maxDecimals: Int): BigDecimal {
    val clean = if (abs(value) < 1e-12) 0.0 else value
    val rounded = BigDecimal.valueOf(clean).setScale(maxDecimals, RoundingMode.HALF_UP).stripTrailingZeros()
    // Avoid "-0" or scientific notation for plain values
    return if (rounded.compareTo(BigDecimal.ZERO) == 0) BigDecimal.ZERO else rounded
  }

  internal fun formatCopyNumber(value: Double, maxDecimals: Int = 6): String {
    if (abs(value) >= 1e15 || (value != 0.0 && abs(value) < 1e-6)) {
      return String.format(Locale.US, "%.4g", value)
    }
    return cleanDecimal(value, maxDecimals).toPlainString()
  }

  internal fun formatNumber(value: Double, maxDecimals: Int = 6): String {
    if (abs(value) >= 1e15 || (value != 0.0 && abs(value) < 1e-6)) {
      return String.format(Locale.US, "%.4g", value)
    }
    val plain = cleanDecimal(value, maxDecimals).toPlainString()
    val negative = plain.startsWith('-')
    val unsigned = if (negative) plain.substring(1) else plain
    val dot = unsigned.indexOf('.')
    val intPart = if (dot >= 0) unsigned.substring(0, dot) else unsigned
    val fracPart = if (dot >= 0) unsigned.substring(dot) else ""
    val grouped = buildString {
      val len = intPart.length
      for (i in 0 until len) {
        if (i > 0 && (len - i) % 3 == 0) append(',')
        append(intPart[i])
      }
    }
    return (if (negative) "-" else "") + grouped + fracPart
  }
}
