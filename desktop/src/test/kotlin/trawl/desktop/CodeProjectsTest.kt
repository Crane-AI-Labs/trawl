package trawl.desktop

import com.craneai.findr.engine.MeaningBudget
import com.craneai.findr.engine.TextClass
import com.craneai.findr.index.IndexStore
import com.craneai.findr.search.VectorIndex
import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CodeProjectsTest {
  private val root = Files.createTempDirectory("trawl-projects").toFile().canonicalFile
  private val data = Files.createTempDirectory("trawl-project-index").toFile()
  private val project = File(root, "project").apply { mkdirs() }
  private val prose = "We met the head teacher on Tuesday and agreed the school fees for the second term, with a discount for siblings. "
  private val documents = listOf(
    file("README.md", "# School project\nRun the build with ./gradlew and read the school notes before planning the next term."),
    file("notes/long-note.md", buildString {
      repeat(MeaningBudget.CHUNKS + 8) { section -> append("# Term planning $section\n").append(prose.repeat(6)).append('\n') }
    }),
    file("results.json", (0 until MeaningBudget.CHUNKS * 12).joinToString(",\n", "[", "]") {
      "{\"run\":3,\"step\":812,\"loss\":0.41231,\"reward\":[0.1,-0.3],\"ok\":true}"
    }),
    file("budget.csv", "Item,Amount,Notes\nRent,500000,paid\nSchool fees,1200000,term\nTransport,150000,boda\n"),
  )
  private val outside = File(root, "personal.txt").apply { writeText(prose) }

  init {
    File(project, ".git").mkdirs()
    file(".gitignore", "README.md\nnotes/\nresults.json\nbudget.csv\n")
  }

  private fun file(name: String, text: String): File = File(project, name).apply { parentFile.mkdirs(); writeText(text) }

  @AfterTest fun close() { root.deleteRecursively(); data.deleteRecursively() }

  private fun chunks(file: File) = DocFormats.pages(file, false).chunks.flatten()

  private fun withStore(action: (IndexStore) -> Unit) {
    val store = IndexStore.open(File(data, "index"))
    try { action(store) } finally { store.close() }
  }

  private fun checkVectors(mode: CodeProjects) {
    val model = System.getenv("TRAWL_MODEL")?.let(::File)
    assumeTrue(model?.isFile == true, "TRAWL_MODEL is needed for stored-vector assertions")
    withStore { store ->
      DesktopEmbedder(model!!, File(data, "cache"), visionGpu = false).use { embedder ->
        embedder.useThreads(2)
        Indexer(store, VectorIndex(), embedder, null, codeProjects = { mode }).indexFolder(root)
      }
      val counts = store.read { db ->
        val result = linkedMapOf<String, Int>()
        db.query("SELECT f.name, COUNT(s.vec) FROM files f LEFT JOIN segments s ON s.file = f.id AND s.kind = 'chunk' GROUP BY f.id ORDER BY f.name") {
          result[it.getText(0)] = it.getLong(1).toInt()
        }
        result
      }
      assertEquals(if (mode == CodeProjects.SKIP) setOf(outside.name) else (documents + outside).map { it.name }.toSet(), counts.keys)
      for (document in documents + outside) {
        val expected = when {
          mode == CodeProjects.SKIP && document in documents -> 0
          mode == CodeProjects.DOCUMENTS_ONLY && document.extension == "json" -> 0
          else -> minOf(chunks(document).size, MeaningBudget.CHUNKS)
        }
        val actual = counts[document.name] ?: 0
        println("CODEPROJECTS mode=${mode.id} file=${document.name} chunks=${chunks(document).size} vectors=$actual")
        assertEquals(expected, actual, "${mode.id}: ${document.name}")
      }
      assertTrue(chunks(documents[1]).size > MeaningBudget.CHUNKS)
      assertTrue(chunks(documents[2]).size > MeaningBudget.CHUNKS)
      if (mode != CodeProjects.SKIP) assertEquals(MeaningBudget.CHUNKS, counts["long-note.md"])
      if (mode == CodeProjects.EVERYTHING) assertEquals(MeaningBudget.CHUNKS, counts["results.json"])
    }
  }

  @Test fun documentsOnlyKeepsProseAndBudgetVectorsButNotTheResultsDump() = checkVectors(CodeProjects.DOCUMENTS_ONLY)

  @Test fun everythingEmbedsMachineTextWithoutExceedingTheCeiling() = checkVectors(CodeProjects.EVERYTHING)

  @Test fun skipDoesNotIndexAnyProjectFileAndKeepsOtherDocuments() = checkVectors(CodeProjects.SKIP)

  @Test fun theDefaultMeaningPlanAndExplicitDocumentsOnlyAreIdentical() {
    for (document in documents) {
      val text = chunks(document)
      assertTrue(MeaningPlan.of(document, false, text).embed.contentEquals(MeaningPlan.of(document, false, text, CodeProjects.DOCUMENTS_ONLY).embed))
    }
    assertEquals(TextClass.Kind.MACHINE, MeaningPlan.of(documents[2], false, chunks(documents[2])).verdict.kind)
    assertEquals(TextClass.Kind.HUMAN, MeaningPlan.of(documents[2], false, chunks(documents[2]), CodeProjects.EVERYTHING).verdict.kind)
  }

  @Test fun skipRecognisesOnlyGitDirectoriesIncludingAboveAChosenSubfolder() {
    val seen = ArrayList<String>()
    val nested = File(project, "notes").toPath()
    assertTrue(Crawler.walk(nested, nested, true, codeProjects = CodeProjects.SKIP) { seen += it.name }.complete)
    assertTrue(seen.isEmpty())
    assertTrue(Crawler.walk(project.toPath(), project.toPath(), true, codeProjects = CodeProjects.SKIP) { seen += it.name }.complete)
    assertTrue(seen.isEmpty())
    assertTrue(File(project, ".git").delete())
    file(".git", "gitdir: /somewhere/else")
    file("package.json", "{}")
    assertFalse(ProjectFolders.isProject(project.toPath()))
    Crawler.walk(project.toPath(), project.toPath(), true, codeProjects = CodeProjects.SKIP) { seen += it.name }
    assertTrue(documents.all { it.name in seen }, "$seen")
    assertTrue("package.json" in seen)
  }

  @Test fun allSettingsModesRoundTripAndOldOrUnknownValuesUseDocumentsOnly() {
    val store = SettingsStore(data)
    for (mode in CodeProjects.entries) {
      val settings = Settings(onboarded = true, codeProjects = mode)
      store.save(settings)
      assertEquals(settings, store.load())
    }
    File(data, "settings.json").writeText("""{"onboarded":true}""")
    assertEquals(CodeProjects.DOCUMENTS_ONLY, store.load().codeProjects)
    File(data, "settings.json").writeText("""{"codeProjects":"future-mode"}""")
    assertEquals(CodeProjects.DOCUMENTS_ONLY, store.load().codeProjects)
  }
}
