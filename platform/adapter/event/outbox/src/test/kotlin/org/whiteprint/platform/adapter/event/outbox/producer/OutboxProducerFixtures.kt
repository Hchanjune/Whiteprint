package org.whiteprint.platform.adapter.event.outbox.producer

import org.whiteprint.platform.core.messaging.model.Event
import org.whiteprint.platform.core.messaging.model.event.external.IntegrationEvent
import org.whiteprint.platform.core.messaging.outbox.EventOutbox
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore
import org.whiteprint.platform.core.messaging.outbox.OutboxEventSerializer
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** 적힌 행을 메모리에 모아 두는 스토어 — producer 가 봉투에 무엇을 실었는지만 본다(DB 없이). */
class RecordingOutboxStore : EventOutboxStore {

    val saved = CopyOnWriteArrayList<EventOutbox>()

    override fun save(outbox: EventOutbox): EventOutbox = outbox.also { saved += it }

    override fun claimPending(limit: Int): List<EventOutbox> = emptyList()

    override fun markPublished(eventId: Long) = Unit

    override fun markFailed(eventId: Long) = Unit

    override fun resetStaleProcessing(olderThan: Instant): Int = 0

    override fun requeueFailed(attemptCount: Int, attemptedBefore: Instant): Int = 0
}

object StubOutboxEventSerializer : OutboxEventSerializer {

    override fun toByteArray(event: Event): ByteArray = event.toString().toByteArray()

    override fun toJson(event: Event): String = event.toString()

    override fun payloadToJson(payload: ByteArray): String = String(payload)

    override fun metadataToJson(metadata: Map<String, String>): String = metadata.toString()

    override fun <T : Event> deserialize(bytes: ByteArray, type: Class<T>): T = throw UnsupportedOperationException()
}

data class SampleEvent(val id: Long = 1L) : IntegrationEvent {
    override val eventType: String = "sample.happened"
    override val schemaVersion: String = "v1"
}
