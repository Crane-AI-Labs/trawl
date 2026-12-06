package com.craneai.findr.ui.common

import com.craneai.findr.R
import com.craneai.findr.core.rethrowIfCancellationOrFatal
import com.craneai.findr.core.runCatchingNonFatal
import com.craneai.findr.core.trawlExceptionHandler
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Verifies [rethrowIfCancellationOrFatal], [runCatchingNonFatal], [trawlExceptionHandler], and [UserErrorMapper]
 * (`G47` Kotlin coroutine & exception safety parity with Desktop).
 */
class CoroutineSafetyAndErrorMapperTest {

  @Test fun rethrowsCancellationAndFatalErrors() {
    try {
      CancellationException("job cancelled").rethrowIfCancellationOrFatal()
      fail("CancellationException must be rethrown")
    } catch (_: CancellationException) {
      // expected
    }

    try {
      StackOverflowError("deep recursion").rethrowIfCancellationOrFatal()
      fail("StackOverflowError must be rethrown")
    } catch (_: StackOverflowError) {
      // expected
    }

    try {
      NoClassDefFoundError("missing").rethrowIfCancellationOrFatal()
      fail("LinkageError must be rethrown")
    } catch (_: LinkageError) {
      // expected
    }

    // OutOfMemoryError is intentionally NOT rethrown so action boundaries can show a friendly message.
    val oom = runCatchingNonFatal { throw OutOfMemoryError("Java heap space") }
    assertTrue(oom.isFailure)
    assertTrue(oom.exceptionOrNull() is OutOfMemoryError)

    // CancellationException must escape runCatchingNonFatal.
    try {
      runCatchingNonFatal { throw CancellationException("cancelled") }
      fail("runCatchingNonFatal must rethrow CancellationException")
    } catch (_: CancellationException) {
      // expected
    }
  }

  @Test fun exceptionHandlerLogsSanitizedWithoutSwallowingCallbackOrCrashingOnCancel() {
    val logs = ArrayList<String>()
    var observed: Throwable? = null
    val handler = trawlExceptionHandler(
      tag = "TestTag",
      log = { logs += it },
      onError = { observed = it },
    )

    // CancellationException is ignored silently.
    handler.handleException(EmptyCoroutineContext, CancellationException("stop"))
    assertTrue(logs.isEmpty())
    assertEquals(null, observed)

    // Unexpected failure logs class name + top frame, never leaks raw message text.
    val boom = IllegalStateException("/private/secret/path/file.pdf crashed")
    handler.handleException(EmptyCoroutineContext, boom)
    assertEquals(1, logs.size)
    assertTrue("Log must include tag and exception class", logs[0].contains("TestTag uncaught: IllegalStateException"))
    assertTrue("Log must never leak raw exception message path", !logs[0].contains("/private/secret/path"))
    assertEquals(boom, observed)
  }

  @Test fun userErrorMapperMapsAllKnownCategoriesAndWalksCauseChains() {
    assertEquals(R.string.err_out_of_memory, UserErrorMapper.toStringRes(OutOfMemoryError("Java heap space")))
    assertEquals(R.string.err_out_of_memory, UserErrorMapper.toStringRes(RuntimeException("Out of memory allocating 64MB")))
    assertEquals(R.string.err_permission_denied, UserErrorMapper.toStringRes(AccessDeniedException("/data/secret")))
    assertEquals(R.string.err_permission_denied, UserErrorMapper.toStringRes(SecurityException("denied")))
    assertEquals(R.string.err_permission_denied, UserErrorMapper.toStringRes(IOException("Operation not permitted")))
    assertEquals(R.string.err_file_missing, UserErrorMapper.toStringRes(NoSuchFileException("/tmp/gone.pdf")))
    assertEquals(R.string.err_file_missing, UserErrorMapper.toStringRes(FileNotFoundException("gone.pdf")))
    assertEquals(R.string.err_disk_full, UserErrorMapper.toStringRes(IOException("write failed: ENOSPC (No space left on device)")))
    assertEquals(R.string.err_index_busy, UserErrorMapper.toStringRes(RuntimeException("SQLITE_BUSY: database is locked")))

    // Wrapped cause chain
    val wrapped = IllegalStateException("outer wrapper", IOException("disk full on /sdcard"))
    assertEquals(R.string.err_disk_full, UserErrorMapper.toStringRes(wrapped))

    // Unknown exception falls back cleanly to generic localized resource (never raw message)
    assertEquals(R.string.err_generic_action_failed, UserErrorMapper.toStringRes(IllegalArgumentException("raw stack internal detail")))
  }
}
