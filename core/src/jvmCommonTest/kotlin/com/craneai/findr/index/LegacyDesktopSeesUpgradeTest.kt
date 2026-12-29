package com.craneai.findr.index

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LegacyDesktopSeesUpgradeTest {
  @get:Rule val tmp = TemporaryFolder()

  @Test fun opensLegacyDesktopV9DatabaseMissingSeesFtsWithoutDataLoss() {
    val dir = tmp.newFolder("legacy-v9")
    val dbFile = File(dir, IndexStore.FILE_NAME)
    val driver = BundledSQLiteDriver()

    val initial = IndexStore.open(dir, driver)
    try {
      initial.write { db ->
        db.run(
          "INSERT INTO files(volume, mediastore_id, uri, rel_path, name, kind, size, mtime, state, fingerprint, date_ms) " +
            "VALUES('primary', 1, '/tmp/receipt.txt', 'Documents/receipt.txt', 'receipt.txt', 'DOCUMENT', 120, 1000, 'understood', 'fp1', 1000)",
        )
        val fid = db.long("SELECT last_insert_rowid()")!!
        db.run("INSERT INTO segments(file, kind, modality) VALUES(?, 'text', 'text')", fid)
        val sid = db.long("SELECT last_insert_rowid()")!!
        db.run("INSERT INTO fts(rowid, name, body) VALUES(?, ?, ?)", sid, "receipt.txt", "October rent receipt paid")
      }
    } finally {
      initial.close()
    }

    // Case 1: Legacy Desktop v9 DB (no sees_fts, no fts_fold, schema=9).
    val raw = Db(driver.open(dbFile.path))
    try {
      raw.exec("DROP TRIGGER IF EXISTS sees_gone")
      raw.exec("DROP TABLE IF EXISTS sees_fts")
      raw.exec("DROP TABLE IF EXISTS fts_fold")
      raw.run("UPDATE meta SET value = '9' WHERE key = ?", Schema.Meta.SCHEMA)
      raw.run("UPDATE meta SET value = '0' WHERE key = ?", Schema.Meta.CLEAN_CLOSE)
      raw.exec("PRAGMA user_version = 9")
    } finally {
      raw.close()
    }

    val reopened = IndexStore.open(dir, driver)
    try {
      reopened.read { db ->
        assertEquals(10L, db.long("PRAGMA user_version"))
        assertEquals(1L, db.long("SELECT COUNT(*) FROM files"))
        assertEquals(1L, db.long("SELECT COUNT(*) FROM segments"))
        assertEquals(1L, db.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'sees_fts'"))
        assertEquals(1L, db.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' AND name = 'sees_gone'"))
        assertEquals(1L, db.long("SELECT v FROM sees_fts_config WHERE k = 'secure-delete'"))
        assertEquals(1L, db.long("SELECT v FROM fts_fold_config WHERE k = 'secure-delete'"))
        assertTrue((db.long("SELECT COUNT(*) FROM fts WHERE fts MATCH 'receipt'") ?: 0L) == 1L)
      }
    } finally {
      reopened.close()
    }

    // Case 2: Already migrated to v10 by an earlier 1.4.0 open that failed on missing sees_fts_config.
    val rawV10 = Db(driver.open(dbFile.path))
    try {
      rawV10.exec("DROP TRIGGER IF EXISTS sees_gone")
      rawV10.exec("DROP TABLE IF EXISTS sees_fts")
      rawV10.run("UPDATE meta SET value = '0' WHERE key = ?", Schema.Meta.CLEAN_CLOSE)
    } finally {
      rawV10.close()
    }

    val healedV10 = IndexStore.open(dir, driver)
    try {
      healedV10.read { db ->
        assertEquals(10L, db.long("PRAGMA user_version"))
        assertEquals(1L, db.long("SELECT COUNT(*) FROM files"))
        assertEquals(1L, db.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'sees_fts'"))
        assertEquals(1L, db.long("SELECT v FROM sees_fts_config WHERE k = 'secure-delete'"))
      }
    } finally {
      healedV10.close()
    }
  }

  @Test fun deletingAndBackfillingUnbackfilledV9ToV10FoldRowsDoesNotThrowCorruptVtab() {
    val dir = tmp.newFolder("legacy-v9-fold-delete")
    val dbFile = File(dir, IndexStore.FILE_NAME)
    val driver = BundledSQLiteDriver()

    val initial = IndexStore.open(dir, driver)
    var legacyFileId = 0L
    try {
      initial.write { db ->
        db.run(
          "INSERT INTO files(volume, mediastore_id, uri, rel_path, name, kind, size, mtime, state, fingerprint, date_ms) " +
            "VALUES('primary', 10, '/tmp/cafe.txt', 'Documents/café.txt', 'café.txt', 'DOCUMENT', 120, 1000, 'understood', 'fp10', 1000)",
        )
        legacyFileId = db.long("SELECT last_insert_rowid()")!!
        db.run("INSERT INTO segments(file, kind, modality) VALUES(?, 'text', 'text')", legacyFileId)
        val sid = db.long("SELECT last_insert_rowid()")!!
        db.run("INSERT INTO fts(rowid, name, body) VALUES(?, ?, ?)", sid, "café.txt", "résumé naïve договор")
        // Simulate another legacy file that stays around for backfill
        db.run(
          "INSERT INTO files(volume, mediastore_id, uri, rel_path, name, kind, size, mtime, state, fingerprint, date_ms) " +
            "VALUES('primary', 11, '/tmp/keep.txt', 'Documents/élèves.txt', 'élèves.txt', 'DOCUMENT', 120, 1000, 'understood', 'fp11', 1000)",
        )
        val keepId = db.long("SELECT last_insert_rowid()")!!
        db.run("INSERT INTO segments(file, kind, modality) VALUES(?, 'text', 'text')", keepId)
        val keepSid = db.long("SELECT last_insert_rowid()")!!
        db.run("INSERT INTO fts(rowid, name, body) VALUES(?, ?, ?)", keepSid, "élèves.txt", "année scolaire résumé")
      }
    } finally {
      initial.close()
    }

    // Downgrade to v9 (no fts_fold yet) so upgrading creates empty fts_fold + cursor=0.
    val raw = Db(driver.open(dbFile.path))
    try {
      raw.exec("DROP TABLE IF EXISTS fts_fold")
      raw.run("UPDATE meta SET value = '9' WHERE key = ?", Schema.Meta.SCHEMA)
      raw.run("UPDATE meta SET value = '0' WHERE key = ?", Schema.Meta.CLEAN_CLOSE)
      raw.exec("PRAGMA user_version = 9")
    } finally {
      raw.close()
    }

    val upgraded = IndexStore.open(dir, driver)
    try {
      // 1. Deleting an unbackfilled legacy file must NOT throw SQLITE_CORRUPT_VTAB (error 11).
      assertEquals(1, upgraded.markDeleted(listOf(legacyFileId)))

      // 2. Inserting a brand-new row into fts + fts_fold BEFORE backfill must NOT cause backfill to fail with PK collision.
      upgraded.write { db ->
        db.run(
          "INSERT INTO files(volume, mediastore_id, uri, rel_path, name, kind, size, mtime, state, fingerprint, date_ms) " +
            "VALUES('primary', 12, '/tmp/new.txt', 'Documents/crème.txt', 'crème.txt', 'DOCUMENT', 120, 2000, 'understood', 'fp12', 2000)",
        )
        val newId = db.long("SELECT last_insert_rowid()")!!
        db.run("INSERT INTO segments(file, kind, modality) VALUES(?, 'text', 'text')", newId)
        val newSid = db.long("SELECT last_insert_rowid()")!!
        db.run("INSERT INTO fts(rowid, name, body) VALUES(?, ?, ?)", newSid, "crème.txt", "crème brûlée")
        db.run("INSERT INTO fts_fold(rowid, fold) VALUES(?, ?)", newSid, "creme brulee")
      }

      // 3. Backfill drains cleanly without duplicate-rowid errors and clears cursor.
      var batches = 0
      while (upgraded.backfillFoldBatch(50) > 0 && batches < 10) batches++
      upgraded.read { db ->
        assertEquals(null, db.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.FTS_FOLD_CURSOR))
        assertTrue((db.long("SELECT COUNT(*) FROM fts_fold_docsize") ?: 0L) >= 2L)
      }
    } finally {
      upgraded.close()
    }
  }
}
