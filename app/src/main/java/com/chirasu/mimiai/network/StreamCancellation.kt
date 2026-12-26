package com.chirasu.mimiai.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import okhttp3.Call

/**
 * Aborts [call] the instant the calling coroutine is cancelled (Stop button).
 *
 * Plain `invokeOnCompletion` only fires once the job has *finished* — but a job blocked inside
 * a socket read never finishes, so the stream ran to the end. `onCancelling = true` fires as
 * soon as cancellation starts; closing the socket then unblocks the read immediately.
 */
@OptIn(InternalCoroutinesApi::class)
suspend fun Call.cancelWithCoroutine() {
    val call = this
    currentCoroutineContext().job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
        if (cause != null) call.cancel()
    }
}

/**
 * Like [runCatching] for per-token parsing, but never swallows coroutine cancellation —
 * otherwise a cancelled `onDelta` is silently ignored and generation keeps going.
 */
inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

/** Throws if the current coroutine was cancelled. */
suspend fun ensureStillActive() {
    currentCoroutineContext().ensureActive()
}
