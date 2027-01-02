package io.github.brainage04.zonekit.android

import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ReceiverQueueTest {
    private class SchedulingFuture : CompletableFuture<Unit>(), ListenableFuture<Unit> {
        override fun addListener(listener: Runnable, executor: Executor) { whenComplete { _, _ -> executor.execute(listener) } }
    }
    @Test fun broadcastFinishesOnlyAfterDurableSchedulingAndArrivalOrderIsPreserved() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val errors = mutableListOf<Exception>()
            val calls = mutableListOf<String>()
            val queue = SerialReceiverQueue(scope) { errors.add(it) }
            val scheduling = SchedulingFuture()
            queue.submit({ geofenceAction({ calls.add("first"); emptyList() }, { fail("No accepted transitions") }, { scheduling }) }, { calls.add("first finished") })
            queue.submit({ calls.add("second") }, { calls.add("second finished") })
            assertEquals(listOf("first"), calls)
            scheduling.complete(Unit)
            assertEquals(listOf("first", "first finished", "second", "second finished"), calls)
            assertTrue(errors.isEmpty())
        } finally { scope.cancel() }
    }
    @Test fun failedSchedulingReleasesTheBroadcastAndAllowsTheNextArrival() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val errors = mutableListOf<Exception>()
            val queue = SerialReceiverQueue(scope) { errors.add(it) }
            val scheduling = SchedulingFuture()
            var finished = false
            var nextFinished = false
            queue.submit({ awaitScheduled(scheduling) }, { finished = true })
            queue.submit({}, { nextFinished = true })
            assertFalse(finished || nextFinished)
            scheduling.completeExceptionally(IllegalStateException("WorkManager database unavailable"))
            assertTrue(finished && nextFinished)
            assertEquals("WorkManager database unavailable", errors.single().message)
        } finally { scope.cancel() }
    }
    @Test fun failedBootRegistrationStillWaitsForDurableOutboxScheduling() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val errors = mutableListOf<Exception>()
            val queue = SerialReceiverQueue(scope) { errors.add(it) }
            val registration = SchedulingFuture()
            val delivery = SchedulingFuture()
            val calls = mutableListOf<String>()
            queue.submit({ bootAction({ registration }, { calls.add("delivery"); delivery }) }, { calls.add("finished") })
            registration.completeExceptionally(IllegalStateException("registration failed"))
            assertEquals(listOf("delivery"), calls)
            delivery.complete(Unit)
            assertEquals(listOf("delivery", "finished"), calls)
            assertEquals("registration failed", errors.single().message)
        } finally { scope.cancel() }
    }

    @Test fun bootWaitsForBothEnqueuesAndAFailedBroadcastDoesNotBlockTheNext() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val errors = mutableListOf<Exception>()
            val queue = SerialReceiverQueue(scope) { errors.add(it) }
            val registration = SchedulingFuture()
            val delivery = SchedulingFuture()
            var finished = false
            queue.submit({ bootAction({ registration }, { delivery }) }, { finished = true })
            assertFalse(finished)
            registration.complete(Unit)
            assertFalse(finished)
            delivery.complete(Unit)
            assertTrue(finished)
            var failedFinished = false
            var nextFinished = false
            queue.submit({ bootAction({ throw IllegalStateException("Scheduling unavailable") }, { delivery }) }, { failedFinished = true })
            queue.submit({}, { nextFinished = true })
            assertTrue(failedFinished && nextFinished)
            assertEquals("Scheduling unavailable", errors.single().message)
        } finally { scope.cancel() }
    }
}
