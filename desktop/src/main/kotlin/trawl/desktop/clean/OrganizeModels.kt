package trawl.desktop.clean

import com.craneai.findr.core.IndexedFile
import java.util.Locale

enum class OrganizeStrategy(val cliKey: String) {
  SMART_TOPICS_MAGNET("smart"),
  SIMILAR_ITEMS("similar"),
  FILE_TYPE("type"),
  YEAR_MONTH("date"),
  TYPE_AND_DATE("type-date"),
  ;

  companion object {
    fun parseCli(raw: String?): OrganizeStrategy? = when (raw?.trim()?.lowercase(Locale.ROOT).orEmpty()) {
      "", "smart", "topics", "magnet" -> SMART_TOPICS_MAGNET
      "similar", "cluster" -> SIMILAR_ITEMS
      "type", "kind" -> FILE_TYPE
      "date", "month", "year-month" -> YEAR_MONTH
      "type-date", "kind-date", "type_date" -> TYPE_AND_DATE
      else -> null
    }
  }
}

data class ProposedMove(
  val file: IndexedFile,
  val sourcePath: String,
  val matchScore: Float? = null,
)

data class ProposedFolder(
  val id: String,
  val name: String,
  val destDir: String,
  val isExistingFolder: Boolean,
  val matchScore: Float? = null,
  val moves: List<ProposedMove>,
)

data class OrganizationPlan(
  val sourceLabel: String,
  val destinationRoot: String,
  val strategy: OrganizeStrategy,
  val folders: List<ProposedFolder>,
  val untouched: List<IndexedFile>,
  val tookMs: Long,
) {
  val totalMoves: Int get() = folders.sumOf { it.moves.size }
  val existingFolderCount: Int get() = folders.count { it.isExistingFolder }
  val newFolderCount: Int get() = folders.count { !it.isExistingFolder }
}

data class OrganizationApplyResult(
  val batchId: String?,
  val movedCount: Int,
  val skippedCount: Int,
  val movedIds: List<Long>,
  val failedPaths: List<String>,
  val errors: Map<String, String> = emptyMap(),
)

data class OrganizationUndoResult(
  val batchId: String,
  val restoredCount: Int,
  val failedPaths: List<String>,
  val errors: Map<String, String> = emptyMap(),
)
