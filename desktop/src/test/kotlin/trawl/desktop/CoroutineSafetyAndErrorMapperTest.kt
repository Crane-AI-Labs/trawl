package trawl.desktop

import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class CoroutineSafetyAndErrorMapperTest {
  @Test
  fun rethrowIfCancellationOrFatalPropagatesCancellationAndStackOverflowButAllowsOomMapping() {
    assertFailsWith<CancellationException> {
      CancellationException("cancelled").rethrowIfCancellationOrFatal()
    }
    assertFailsWith<StackOverflowError> {
      StackOverflowError("deep").rethrowIfCancellationOrFatal()
    }
    // OutOfMemoryError is allowed to be caught at user-action boundaries so UserErrorMapper shows localized copy.
    OutOfMemoryError("Java heap space").rethrowIfCancellationOrFatal()
    IOException("disk").rethrowIfCancellationOrFatal()
  }

  @Test
  fun runCatchingNonFatalPropagatesCancellationAndCapturesRecoverableFailures() {
    assertFailsWith<CancellationException> {
      runCatchingNonFatal { throw CancellationException("stop") }
    }
    val err = runCatchingNonFatal { throw IOException("transient") }
    assertTrue(err.isFailure)
    assertTrue(err.exceptionOrNull() is IOException)
  }

  @Test
  fun userErrorMapperTranslatesRawJvmExceptionsToFriendlyLocalizedCopyWithoutLeakingMessages() {
    Strings.use(Locale.ENGLISH)

    val oom = UserErrorMapper.toUserMessage(OutOfMemoryError("Java heap space"), "clean_error_failed")
    assertFalse("Java heap space" in oom, "Must never leak raw JVM OOM text: $oom")
    assertTrue("memory" in oom.lowercase(Locale.ROOT), "Expected friendly memory message, got: $oom")

    val wrappedOom = UserErrorMapper.toUserMessage(RuntimeException("wrapper", OutOfMemoryError("Java heap space")))
    assertEquals(oom, wrappedOom)

    val denied = UserErrorMapper.toUserMessage(AccessDeniedException("/var/tmp/trawl-secret/tax.pdf"))
    assertFalse("/var/tmp/trawl-secret" in denied, "Must never leak file paths: $denied")
    assertTrue("permission" in denied.lowercase(Locale.ROOT), "Expected permission message, got: $denied")

    val missing = UserErrorMapper.toUserMessage(NoSuchFileException("/var/tmp/trawl-secret/gone.pdf"))
    assertFalse("/var/tmp/trawl-secret" in missing)
    assertEquals(t("err_file_missing"), missing)

    val fnf = UserErrorMapper.toUserMessage(FileNotFoundException("/var/tmp/trawl-secret/gone2.pdf"))
    assertEquals(t("err_file_missing"), fnf)

    val full = UserErrorMapper.toUserMessage(IOException("No space left on device"))
    assertEquals(t("err_disk_full"), full)

    val busy = UserErrorMapper.toUserMessage(RuntimeException("SQLITE_BUSY: database is locked"))
    assertFalse("SQLITE_BUSY" in busy)
    assertEquals(t("err_index_busy"), busy)

    val generic = UserErrorMapper.toUserMessage(IllegalStateException("internal raw detail 0xdeadbeef"), "organize_move_failed")
    assertFalse("0xdeadbeef" in generic, "Fallback must never echo raw throwable.message: $generic")
    assertEquals(t("organize_move_failed"), generic)
  }

  @Test
  fun trawlExceptionHandlerLogsSanitizedUncaughtExceptionWithoutCrashingScope() = runBlocking {
    val logs = ArrayList<String>()
    var captured: Throwable? = null
    val scope = CoroutineScope(
      SupervisorJob() + Dispatchers.Default + trawlExceptionHandler("test-scope", { logs += it }) { captured = it },
    )
    try {
      val job = scope.launch { throw IllegalStateException("boom /var/tmp/trawl-private/secret.pdf") }
      job.join()
      assertNotNull(captured)
      assertTrue(logs.any { "test-scope uncaught: IllegalStateException" in it }, "Expected sanitized log, got $logs")
      assertTrue(logs.none { "/var/tmp/trawl-private" in it }, "Exception handler must not leak raw message paths: $logs")

      // Sibling coroutine still runs cleanly because of SupervisorJob.
      var siblingRan = false
      val job2 = scope.launch {
        delay(5)
        siblingRan = true
      }
      job2.join()
      assertTrue(siblingRan)
    } finally {
      scope.cancel()
    }
  }

  @Test
  fun appLogExceptionWritesSanitizedStackFramesWithoutLeakingUserPaths() {
    val tmp = Files.createTempDirectory("trawl-applog-ex").toFile()
    try {
      val sink = ArrayList<String>()
      val appLog = AppLog(tmp, home = "/var/tmp/trawl-demo", sink = { sink += it })
      appLog.logException("organizePlan", IllegalStateException("/var/tmp/trawl-demo/Documents/secret.pdf"))
      assertTrue(sink.size >= 2, "Expected error line + trace line: $sink")
      assertTrue(sink.any { "IllegalStateException" in it }, "Expected error class in log: $sink")
      assertTrue(sink.any { "CoroutineSafetyAndErrorMapperTest" in it }, "Expected stack trace frames in log: $sink")
      assertTrue(sink.none { "alice" in it || "secret.pdf" in it }, "Must never leak personal path/message in AppLog: $sink")
    } finally {
      tmp.deleteRecursively()
    }
  }
}
