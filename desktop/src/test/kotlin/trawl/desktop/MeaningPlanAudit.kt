package trawl.desktop

import com.craneai.findr.core.FileKind
import com.craneai.findr.engine.MeaningBudget
import com.craneai.findr.engine.TextClass
import org.json.JSONObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The read-only audit behind the vector budget (internal/research/heat-fixes.md, fix 2). It does nothing unless TRAWL_PLAN_AUDIT is set:
 * a list of folders separated by ':' to count (code projects, document folders), and optionally TRAWL_PLAN_WORLD, a Context Bench
 * `files.jsonl`. It prints aggregates only: files by verdict, vectors with every chunk embedded against [MeaningPlan], and every
 * README, docs/, notes or Markdown file that would lose its meaning vectors (the list must be empty). No file content is printed.
 *
 *   TRAWL_PLAN_AUDIT=/mnt/data/findr:/mnt/data/crane-kit TRAWL_PLAN_WORLD=.../files.jsonl gradlew -p desktop test --tests '*MeaningPlanAudit*'
 */
class MeaningPlanAudit {
  private val roots = System.getenv("TRAWL_PLAN_AUDIT")?.split(':')?.filter { it.isNotBlank() }.orEmpty()
  private val world = System.getenv("TRAWL_PLAN_WORLD")?.takeIf { it.isNotBlank() }
  private val skipDirs = setOf("node_modules", "build", "venv", "__pycache__", "dist", "target")
  private val humanNamed = Regex("(^|/)(readme|changelog|notes?|license|contributing|todo)[^/]*$|(^|/)(docs?|notes)/|\\.(md|markdown|rst)$", RegexOption.IGNORE_CASE)

  @Test fun countWhatTheBudgetKeeps() {
    if (roots.isEmpty() && world == null) return
    for (root in roots.map(::File)) {
      val reasons = sortedMapOf<String, Int>()
      var before = 0L; var after = 0L; var files = 0
      val flagged = ArrayList<String>()
      val machineDirs = sortedMapOf<String, Int>()
      root.walkTopDown().onEnter { it == root || (!it.name.startsWith('.') && it.name !in skipDirs) }.filter { it.isFile }.forEach { f ->
        val rel = f.relativeTo(root).path
        val kind = runCatching { DocFormats.classify(f.toPath(), f.name, rel) }.getOrNull()
        if (kind != FileKind.DOCUMENT && kind != FileKind.PDF) return@forEach
        val isPdf = f.name.lowercase().endsWith(".pdf")
        val pages = runCatching { DocFormats.pages(f, isPdf) }.getOrNull() ?: return@forEach
        if (pages.failure != null) return@forEach
        val chunks = pages.chunks.flatten()
        val plan = MeaningPlan.of(f, isPdf, chunks)
        files++
        before += chunks.size; after += plan.vectors
        reasons.merge("${plan.verdict.kind}/${plan.verdict.why}", 1, Int::plus)
        if (plan.verdict.kind == TextClass.Kind.MACHINE) {
          machineDirs.merge("${File(rel).parent ?: "."} *.${f.extension.ifEmpty { "(none)" }} ${plan.verdict.why}", 1, Int::plus)
          if (humanNamed.containsMatchIn(rel)) flagged += rel
        }
      }
      println("PLAN root=$root documents=$files vectors $before -> $after (${if (before > 0) 100 - after * 100 / before else 0}% fewer) $reasons")
      flagged.forEach { println("PLAN   FLAG human-named made words-only: $it") }
      machineDirs.forEach { (k, n) -> println("PLAN   machine $n x $k") }
      println("PLAN   flagged=${flagged.size}")
    }
    world?.let { path ->
      var docs = 0; var machine = 0; var over = 0
      File(path).forEachLine { line ->
        val d = JSONObject(line)
        if (d.getString("kind") != "DOCUMENT") return@forEachLine
        val segs = d.getJSONArray("segs")
        val chunks = (0 until segs.length()).map { segs.getJSONObject(it) }.filter { it.optString("k") == "chunk" && it.has("t") }.map { it.getString("t") }
        val text = chunks.joinToString(" ")
        docs++
        if (TextClass.of(text, text.toByteArray().size.toLong()).kind == TextClass.Kind.MACHINE) { machine++; println("PLAN   FLAG world document made words-only: ${d.getString("name")}") }
        if (chunks.size > MeaningBudget.CHUNKS) over++
      }
      println("PLAN world=$path documents=$docs machine=$machine overBudget=$over")
      assertEquals(0, machine, "no Context Bench document loses its meaning vectors")
    }
  }
}
