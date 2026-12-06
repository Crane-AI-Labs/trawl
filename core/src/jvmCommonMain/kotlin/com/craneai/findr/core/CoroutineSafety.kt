package com.craneai.findr.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * Shared coroutine & exception safety helpers for Trawl (`:core`, Android `:app`, and Desktop).
 *
 * Hard invariants enforced alongside `garden-lint.py` rule `G47`:
 * 1. Never swallow [CancellationException] inside coroutine/suspend `catch` blocks — structured cancellation must
 *    always propagate so cancelled jobs stop promptly.
 * 2. Never swallow truly unrecoverable JVM errors ([ThreadDeath], [StackOverflowError], [LinkageError], or non-OOM
 *    [VirtualMachineError]). [OutOfMemoryError] is allowed to be caught at user-action boundaries so Trawl can log a
 *    sanitized error and show a warm localized message instead of crashing or leaking `"Java heap space"`.
 * 3. Every top-level [kotlinx.coroutines.CoroutineScope] and interactive Compose `rememberSafeCoroutineScope` attaches a
 *    [CoroutineExceptionHandler] so unexpected coroutine failures are logged cleanly instead of crashing the process.
 */
fun Throwable.rethrowIfCancellationOrFatal() {
  when {
    this is CancellationException -> throw this
    this is StackOverflowError -> throw this
    this is VirtualMachineError && this !is OutOfMemoryError -> throw this
    this is LinkageError -> throw this
    this.javaClass.name == "java.lang.ThreadDeath" -> throw this
  }
}

/**
 * Coroutine-safe alternative to Kotlin's stdlib [runCatching]: always rethrows [CancellationException] and fatal JVM
 * errors while returning [Result.failure] for recoverable exceptions (and [OutOfMemoryError] at action boundaries).
 */
inline fun <R> runCatchingNonFatal(block: () -> R): Result<R> = try {
  Result.success(block())
} catch (t: Throwable) {
  t.rethrowIfCancellationOrFatal()
  Result.failure(t)
}

/**
 * Creates a [CoroutineExceptionHandler] that logs sanitized error details + top stack frame via [log] without leaking
 * file paths or raw JVM strings to users.
 */
fun trawlExceptionHandler(
  tag: String,
  log: (String) -> Unit = { FindrLog.w(tag, it) },
  onError: ((Throwable) -> Unit)? = null,
): CoroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
  if (throwable is CancellationException) return@CoroutineExceptionHandler
  val topFrame = throwable.stackTrace.firstOrNull()?.let {
    " at ${it.className}.${it.methodName}(${it.fileName}:${it.lineNumber})"
  }.orEmpty()
  log("$tag uncaught: ${throwable.javaClass.simpleName}$topFrame")
  onError?.invoke(throwable)
}
