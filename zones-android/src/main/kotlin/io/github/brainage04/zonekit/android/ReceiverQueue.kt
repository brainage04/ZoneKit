package io.github.brainage04.zonekit.android

import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

private val directExecutor = Executor { it.run() }
internal suspend fun <T> awaitScheduled(future: ListenableFuture<T>): T = suspendCancellableCoroutine { continuation ->
    future.addListener({
        if (continuation.isActive) {
            try { continuation.resume(future.get()) }
            catch (e: ExecutionException) { continuation.resumeWithException(e.cause ?: e) }
            catch (e: java.util.concurrent.CancellationException) { continuation.cancel(e) }
            catch (e: Exception) { continuation.resumeWithException(e) }
        }
    }, directExecutor)
}
internal class SerialReceiverQueue(scope: CoroutineScope, private val onFailure: (Exception) -> Unit) {
    private data class Pending(val action: suspend () -> Unit, val finish: () -> Unit)
    private val pending = Channel<Pending>(Channel.UNLIMITED)
    init {
        scope.launch {
            for (item in pending) {
                try { item.action() }
                catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    onFailure(e)
                } finally { item.finish() }
            }
        }
    }
    fun submit(action: suspend () -> Unit, finish: () -> Unit) {
        check(pending.trySend(Pending(action, finish)).isSuccess) { "Receiver queue is closed" }
    }
}
