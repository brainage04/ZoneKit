package io.github.brainage04.zonekit.android

class OutboxDrainer(private val store: ZoneFileStore) {
    fun drain(shouldStop: () -> Boolean = { false }): Boolean {
        val settings = store.read()
        if (!settings.canDeliver()) return true
        val connection = settings.deliveryConnection()
        val emitter = WebhookEmitter(settings.serverUrl, settings.token)
        while (!shouldStop()) {
            val current = store.read()
            if (!current.webhookEnabled || current.deliveryConnection() != connection) return true
            val event = current.outbox.firstOrNull() ?: return true
            val requestStarted = store.beginServerRequest()
            val result = emitter.emit(event)
            if (shouldStop()) return false
            when (result) {
                is HttpResult.Delivered -> store.complete(event.id, connection, "Delivered", result.body, requestStarted)
                is HttpResult.Rejected -> store.complete(event.id, connection, "Rejected: ${result.reason}", requestStarted = requestStarted)
                is HttpResult.Retryable -> {
                    val updated = store.update {
                        if (it.deliveryConnection() != connection || !it.webhookEnabled || it.outbox.firstOrNull()?.id != event.id) it
                        else it.copy(deliveryStatus = "Retry pending: ${result.reason}",
                            deliveryFailures = if (result.authenticationRejected) 0 else it.deliveryFailures + 1,
                            deliveryRetryDelaySeconds = deliveryFailureDelaySeconds(result.authenticationRejected, it.deliveryFailures + 1))
                    }
                    if (updated.deliveryConnection() != connection || !updated.webhookEnabled) return true
                    if (updated.outbox.firstOrNull()?.id == event.id) return false
                }
            }
        }
        return false
    }
}
