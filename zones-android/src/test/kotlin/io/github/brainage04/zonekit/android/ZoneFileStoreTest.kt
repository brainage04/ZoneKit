package io.github.brainage04.zonekit.android

import io.github.brainage04.zonekit.*
import java.io.File
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ZoneFileStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun event(type: ZoneTransition.Type, time: String, id: String) =
        ZoneTransition("home", type, Instant.parse("2026-12-14T${time}Z"), id)
    private fun configured(file: File = File(temporary.root, "zones.json")) = ZoneFileStore(file).also { store ->
        store.update { it.copy(zones = listOf(
            Zone("home", "Home", GeoPoint(0.0, 0.0), 150f, "home"),
            Zone("office", "Office", GeoPoint(0.0, 0.0), 150f, "office"),
        ), webhookEnabled = true) }
    }
    @Test fun discardsAnUncommittedWriteWithoutReplacingCommittedState() {
        val file = File(temporary.root, "zones.json")
        val store = configured(file)
        store.recordManual(event(ZoneTransition.Type.EXIT, "07:00:00", "saved"))
        val committed = store.read()
        File(file.path + ".new").writeText("uncommitted data")
        assertEquals(committed, ZoneFileStore(file).read())
        assertFalse(File(file.path + ".new").exists())
    }
    @Test fun persistsSnapshotAndOutboxTogetherAndRestores() {
        val file = File(temporary.root, "zones.json")
        val store = configured(file)
        val enter = event(ZoneTransition.Type.ENTER, "07:00:00", "enter")
        store.record(listOf(enter))
        val restored = ZoneFileStore(file).read()
        assertTrue(restored.snapshot.zones.getValue("home").inside)
        assertEquals(listOf("enter"), restored.outbox.map { it.id })
        assertEquals(store.read(), restored)
        assertFalse(File(file.path + ".new").exists())
    }
    @Test fun automaticEnterManualExitAutomaticEnterAllReachOutbox() {
        val store = configured()
        store.record(listOf(event(ZoneTransition.Type.ENTER, "07:00:00", "first").copy(zoneId = "office")))
        store.recordManual(event(ZoneTransition.Type.EXIT, "07:01:00", "manual").copy(zoneId = "office"))
        val persistedCorrection = ZoneFileStore(File(temporary.root, "zones.json")).read()
        assertFalse(persistedCorrection.snapshot.zones.getValue("office").inside)
        assertEquals(listOf("first", "manual"), persistedCorrection.outbox.map { it.id })
        store.record(listOf(event(ZoneTransition.Type.ENTER, "07:02:00", "return").copy(zoneId = "office")))
        assertEquals(listOf("first", "manual", "return"), store.read().outbox.map { it.id })
        assertEquals(listOf("office", "office", "office"), store.read().outbox.map { it.zone })
        assertTrue(store.read().snapshot.zones.getValue("office").inside)
    }
    @Test fun lateDepartureIsDeliveredWithoutRewindingPresence() {
        val store = configured()
        val enter = event(ZoneTransition.Type.ENTER, "07:05:00", "enter")
        val lateExit = event(ZoneTransition.Type.EXIT, "07:00:00", "late")
        val exit = event(ZoneTransition.Type.EXIT, "09:00:00", "exit")
        store.record(listOf(enter)); store.record(listOf(lateExit))
        assertTrue(store.read().snapshot.zones.getValue("home").inside)
        store.record(listOf(exit))
        assertEquals(listOf(enter, lateExit, exit).map { it.occurredAt.toEpochMilli() }, store.read().outbox.map { it.occurredAt })
        assertFalse(store.read().snapshot.zones.getValue("home").inside)
    }
    @Test fun failedUpdateLeavesThePreviousCommittedSnapshotAndOutbox() {
        val file = File(temporary.root, "zones.json")
        val store = configured(file)
        store.record(listOf(event(ZoneTransition.Type.ENTER, "07:00:00", "enter")))
        val before = file.readBytes()
        try { store.update { throw IllegalArgumentException("Rejected change") }; fail("Change should fail") }
        catch (_: IllegalArgumentException) { }
        assertArrayEquals(before, file.readBytes())
        assertEquals(store.read(), ZoneFileStore(file).read())
    }
    @Test fun explicitCorrectionQueuesEvenWhenPresenceAlreadyAgrees() {
        val store = configured()
        store.record(listOf(event(ZoneTransition.Type.EXIT, "07:00:00", "auto")))
        store.recordManual(event(ZoneTransition.Type.EXIT, "07:01:00", "correction"))
        assertEquals(listOf("auto", "correction"), store.read().outbox.map { it.id })
        assertFalse(store.read().snapshot.zones.getValue("home").inside)
    }
    @Test fun localOnlyParkingDeliversRepeatedDwellButNeverNeedsWebhookWork() {
        val store = configured()
        store.update { it.copy(webhookEnabled = false, debounceDwell = false) }
        val dwell = event(ZoneTransition.Type.DWELL, "07:00:00", "dwell")
        assertEquals(listOf(dwell), store.record(listOf(dwell)))
        val repeated = dwell.copy(id = "repeated", occurredAt = dwell.occurredAt.plusSeconds(3600))
        assertEquals(listOf(repeated), store.record(listOf(repeated)))
        val exit = event(ZoneTransition.Type.EXIT, "09:00:00", "exit")
        assertEquals(listOf(exit), store.record(listOf(exit)))
        assertTrue(store.read().outbox.isEmpty())
        assertFalse(store.deliveryNeeded())
    }
    @Test fun completionHistoryIsBoundedAndRecentRetriesStayIdempotent() {
        val store = configured()
        val count = ZoneFileStore.MAX_COMPLETED_IDS + 3
        repeat(count) { index ->
            val transition = event(ZoneTransition.Type.EXIT, "07:00:00", "event-$index")
            store.recordManual(transition)
            store.complete(transition.id, store.read().deliveryConnection(), "Delivered", requestStarted = store.beginServerRequest())
        }
        val state = store.read()
        assertEquals(ZoneFileStore.MAX_COMPLETED_IDS, state.completedIds.size)
        assertFalse("event-0" in state.completedIds)
        val recent = event(ZoneTransition.Type.EXIT, "07:00:00", "event-${count - 1}")
        store.recordManual(recent)
        assertTrue(store.read().outbox.isEmpty())
        store.recordManual(recent.copy(id = "event-0"))
        assertEquals(listOf("event-0"), store.read().outbox.map { it.id })
    }
    @Test fun duplicateCompletionDoesNotResetTheNextEventsFailureOrOverwriteItsStatus() {
        val store = configured()
        val connection = store.read().deliveryConnection()
        store.recordManual(event(ZoneTransition.Type.EXIT, "07:00:00", "first"))
        store.recordManual(event(ZoneTransition.Type.ENTER, "07:10:00", "second"))
        val started = store.beginServerRequest()
        store.complete("first", connection, "Delivered", requestStarted = started)
        val failed = store.update { it.copy(deliveryFailures = 2, deliveryStatus = "Retry pending", deliveryRetryDelaySeconds = 60) }
        store.complete("first", connection, "Rejected", requestStarted = started)
        assertEquals(failed, store.read())
    }

    @Test fun deliveryWithoutStatusDoesNotEraseOrSupersedeAStatusFetch() {
        val file = File(temporary.root, "zones.json")
        val store = configured(file)
        val status = Json.parseToJsonElement("""{"state":{"phase":"work"}}""").jsonObject
        store.update { it.withServerResponse(status, 1, Instant.EPOCH) }
        val refresh = store.beginServerRequest()
        store.recordManual(event(ZoneTransition.Type.EXIT, "07:00:00", "exit"))
        val ack = Json.parseToJsonElement("""{"ok":true}""").jsonObject
        store.complete("exit", store.read().deliveryConnection(), "Delivered", ack, store.beginServerRequest())
        val reopened = ZoneFileStore(file)
        assertTrue(reopened.read().outbox.isEmpty())
        assertEquals(status, reopened.read().serverResponse)
        val newer = Json.parseToJsonElement("""{"state":{"phase":"lunch"}}""").jsonObject
        assertEquals(newer, reopened.update { it.withServerResponse(newer, refresh) }.serverResponse)
    }

    @Test fun badOptionalStatusCannotStrandAnAcknowledgedEventAfterRestart() {
        val file = File(temporary.root, "zones.json")
        val store = configured(file)
        val prior = Json.parseToJsonElement("""{"config":{"departureWindow":{"timeZone":"Australia/Brisbane"}}}""").jsonObject
        store.update { it.withServerResponse(prior, 1, Instant.EPOCH) }
        for ((id, window) in listOf("""{"timeZone":"Not/AZone"}""", "false").withIndex()) {
            store.recordManual(event(ZoneTransition.Type.EXIT, "07:00:00", id.toString()))
            val reply = Json.parseToJsonElement("""{"ok":true,"config":{"departureWindow":$window}}""").jsonObject
            store.complete(id.toString(), store.read().deliveryConnection(), "Delivered", reply, store.beginServerRequest())
            val reopened = ZoneFileStore(file).read()
            assertTrue(reopened.outbox.isEmpty())
            assertTrue(id.toString() in reopened.completedIds)
            assertEquals(prior, reopened.serverResponse)
            assertEquals("1970-01-01", reopened.serverResponseDate)
        }
    }

    @Test fun pendingAndCompletedIdsSurviveRestoreWithoutDuplicateDelivery() {
        val file = File(temporary.root, "zones.json")
        val store = configured(file)
        val event = event(ZoneTransition.Type.EXIT, "07:00:00", "id")
        store.recordManual(event); store.recordManual(event)
        assertEquals(1, store.read().outbox.size)
        store.complete(event.id, store.read().deliveryConnection(), "Delivered", requestStarted = store.beginServerRequest())
        val restored = ZoneFileStore(file)
        restored.recordManual(event)
        assertTrue(restored.read().outbox.isEmpty())
    }
}
