package com.craneai.findr.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import com.craneai.findr.core.FindrLog
import com.craneai.findr.core.trawlExceptionHandler
import kotlinx.coroutines.CoroutineScope

/**
 * Composition-bound [CoroutineScope] with an attached [trawlExceptionHandler] so an unexpected failure in an
 * interactive UI action is logged cleanly without crashing the surrounding Compose tree.
 */
@Composable
fun rememberSafeCoroutineScope(
  tag: String,
  onError: ((Throwable) -> Unit)? = null,
): CoroutineScope = rememberCoroutineScope {
  trawlExceptionHandler(
    tag = tag,
    log = { FindrLog.w(tag, it) },
    onError = onError,
  )
}
