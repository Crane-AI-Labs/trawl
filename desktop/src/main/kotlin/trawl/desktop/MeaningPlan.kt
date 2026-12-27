package trawl.desktop

import com.craneai.findr.engine.MeaningBudget
import com.craneai.findr.engine.TextClass
import com.craneai.findr.extract.DocFormat
import java.io.File

/**
 * Which chunks of a document get meaning vectors on this computer. Every chunk keeps its words either way. [TextClass] tells a person's
 * text from machine text (code, logs, dumps, generated tables: words only) by what the text is, never by its name or folder; the formats
 * people write in (PDF, Office, OpenDocument, ePub, RTF) are a person's by construction. Within a person's long document [MeaningBudget]
 * picks the opening, the chunks with headings and an even spread; the headings are read from the file again only for such a document.
 */
object MeaningPlan {
  private val PERSON_FORMATS = setOf(
    DocFormat.PDF, DocFormat.DOCX, DocFormat.XLSX, DocFormat.PPTX, DocFormat.ODT, DocFormat.ODS, DocFormat.ODP, DocFormat.EPUB, DocFormat.RTF,
  )

  class Plan(val embed: BooleanArray, val verdict: TextClass.Verdict) {
    val vectors: Int get() = embed.count { it }
  }

  fun of(file: File, isPdf: Boolean, chunks: List<String>, mode: CodeProjects = CodeProjects.DOCUMENTS_ONLY): Plan {
    if (mode == CodeProjects.SKIP && ProjectFolders.insideProject(file.toPath().toAbsolutePath().parent)) return Plan(BooleanArray(chunks.size), TextClass.Verdict(TextClass.Kind.MACHINE, "project skipped"))
    val format = if (isPdf) DocFormat.PDF else DocFormats.formatOf(file)
    val verdict =
      if (mode == CodeProjects.EVERYTHING) TextClass.Verdict(TextClass.Kind.HUMAN, "everything setting")
      else if (format in PERSON_FORMATS) TextClass.Verdict(TextClass.Kind.HUMAN, "document format")
      else TextClass.of(chunks.joinToString(" "), file.length(), table = format == DocFormat.DELIMITED)
    if (verdict.kind == TextClass.Kind.MACHINE) return Plan(BooleanArray(chunks.size), verdict)
    val headings =
      if (chunks.size <= MeaningBudget.CHUNKS || format == DocFormat.PDF) emptyList()
      else runCatching { MeaningBudget.headings(DocFormats.read(file).pages) }.getOrDefault(emptyList())
    return Plan(MeaningBudget.chosen(chunks, headings), verdict)
  }
}
