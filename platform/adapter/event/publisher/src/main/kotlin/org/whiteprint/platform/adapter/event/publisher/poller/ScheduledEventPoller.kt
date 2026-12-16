package org.whiteprint.platform.adapter.event.publisher.poller

import io.github.hchanjune.omk.core.annotations.ManagedSchedule
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.whiteprint.platform.adapter.event.publisher.configuration.EventPublisherAutoConfigurationProperties
import org.whiteprint.platform.core.messaging.contract.EventEnveloper
import org.whiteprint.platform.core.messaging.outbox.EventOutbox
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore
import org.whiteprint.platform.core.messaging.publisher.EventPoller
import org.whiteprint.platform.core.messaging.publisher.EventPublisher
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.math.pow

/**
 * 아웃박스 폴러 — PENDING 을 잡아 내보내고, **전달 결과를 확인한 뒤에만** PUBLISHED 로 표시한다.
 *
 * 한 배치는 먼저 전부 내보낸 다음 결과를 모아서 기다린다(건마다 기다리면 브로커 왕복만큼 느려진다).
 * 내보내는 순서는 잡은 순서 그대로다. 기다리는 시간은 배치 전체에 [publishTimeoutMillis] 한 번이다.
 *
 * 실패한 행은 FAILED 가 되고 [retryFailed] 가 백오프 뒤 PENDING 으로 되돌린다. 총 시도 횟수가
 * [EventPublisherAutoConfigurationProperties.Retry.maxAttempts] 에 닿으면 FAILED 로 남는다.
 * 실패한 이벤트는 뒤의 이벤트보다 늦게 나가고, 결과 확인 전에 죽으면 같은 이벤트가 다시 나간다 —
 * 전달은 "적어도 한 번"이며 순서·중복은 받는 쪽(인박스의 eventId 중복 차단, 멱등 리스너)이 감당한다.
 * 내부 이벤트(INTERNAL)도 같은 경로라 리스너 예외가 나면 재시도 때 모든 리스너가 다시 불린다.
 */
open class ScheduledEventPoller(
    private val outboxEventStore: EventOutboxStore,
    private val eventEnveloper: EventEnveloper,
    private val producer: EventPublisher,
    private val claimTimeoutMillis: Long = 300_000L,
    private val publishTimeoutMillis: Long = 30_000L,
    private val retry: EventPublisherAutoConfigurationProperties.Retry = EventPublisherAutoConfigurationProperties.Retry(),
) : EventPoller {

    init {
        require(publishTimeoutMillis > 0) { "adapter.event.publisher.publish-timeout-millis must be positive: $publishTimeoutMillis" }
        require(retry.maxAttempts >= 1) { "adapter.event.publisher.retry.max-attempts must be at least 1: ${retry.maxAttempts}" }
        require(retry.backoffMillis > 0) { "adapter.event.publisher.retry.backoff-millis must be positive: ${retry.backoffMillis}" }
        require(retry.backoffMultiplier >= 1.0) { "adapter.event.publisher.retry.backoff-multiplier must be at least 1: ${retry.backoffMultiplier}" }
        require(retry.maxBackoffMillis >= retry.backoffMillis) {
            "adapter.event.publisher.retry.max-backoff-millis must not be less than backoff-millis: ${retry.maxBackoffMillis}"
        }
    }

    private val logger = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelay = 1000)
    @ManagedSchedule(quietWhenEmpty = true)
    override fun pollOnce(): Int {
        val events = outboxEventStore.claimPending(limit = 100)
        if (events.isEmpty()) return 0

        val results = events.map { event -> event to send(event) }

        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(publishTimeoutMillis)
        results.forEach { (event, result) ->
            val failure = await(result, deadlineNanos)
            if (failure == null) {
                markPublishedWithRetry(event.eventId)
            } else {
                recordFailure(event, failure)
            }
        }

        return events.size
    }

    @Scheduled(fixedDelay = 60_000)
    @ManagedSchedule(quietWhenEmpty = true)
    open fun recoverStaleProcessing(): Int {
        val threshold = Instant.now().minusMillis(claimTimeoutMillis)
        return outboxEventStore.resetStaleProcessing(threshold)
    }

    /**
     * 재시도 스케줄러 — 백오프가 지난 FAILED 를 PENDING 으로 되돌린다(다음 폴이 다시 내보낸다).
     * 시도 횟수가 상한에 닿은 행은 대상이 아니다.
     */
    @Scheduled(fixedDelay = 30_000)
    @ManagedSchedule(quietWhenEmpty = true)
    open fun retryFailed(): Int {
        val now = Instant.now()
        var requeued = 0
        for (attemptCount in 1 until retry.maxAttempts) {
            requeued += outboxEventStore.requeueFailed(attemptCount, now.minusMillis(backoffMillisAfter(attemptCount)))
        }
        return requeued
    }

    private fun send(event: EventOutbox): CompletableFuture<Void?> =
        try {
            producer.publish(eventEnveloper.envelope(event))
        } catch (exception: Exception) {
            CompletableFuture.failedFuture(exception)
        }

    /** 결과를 기한까지 기다린다. 전달이 확인되면 null, 아니면 실패 원인. */
    private fun await(result: CompletableFuture<Void?>, deadlineNanos: Long): Throwable? =
        try {
            result.get((deadlineNanos - System.nanoTime()).coerceAtLeast(0L), TimeUnit.NANOSECONDS)
            null
        } catch (exception: ExecutionException) {
            exception.cause ?: exception
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            exception
        } catch (exception: Exception) {
            exception
        }

    private fun recordFailure(event: EventOutbox, failure: Throwable) {
        if (event.attemptCount >= retry.maxAttempts) {
            logger.error(
                "Outbox event publish failed, retries exhausted — eventType={}, eventId={}, attempts={}. " +
                    "재시도를 모두 썼습니다. FAILED 로 남으며 원인을 고친 뒤 수동으로 되돌려야 합니다.",
                event.eventType, event.eventId, event.attemptCount, failure,
            )
        } else {
            logger.warn(
                "Outbox event publish failed — eventType={}, eventId={}, attempt={}/{}. 백오프 뒤 다시 시도합니다.",
                event.eventType, event.eventId, event.attemptCount, retry.maxAttempts, failure,
            )
        }
        safeMarkFailed(event.eventId)
    }

    private fun backoffMillisAfter(attemptCount: Int): Long =
        (retry.backoffMillis * retry.backoffMultiplier.pow(attemptCount - 1))
            .coerceAtMost(retry.maxBackoffMillis.toDouble())
            .toLong()

    private fun markPublishedWithRetry(eventId: Long) {
        repeat(3) { attempt ->
            try {
                outboxEventStore.markPublished(eventId)
                return
            } catch (e: Exception) {
                if (attempt == 2) {
                    logger.error("markPublished 최종 실패, 유령으로 남김: $eventId", e)
                    return
                }
                logger.warn("markPublished 실패 (${attempt + 1}/3): $eventId")
                Thread.sleep(50L)
            }
        }
    }

    private fun safeMarkFailed(eventId: Long) {
        runCatching { outboxEventStore.markFailed(eventId) }
            .onFailure { logger.error("markFailed 실패: $eventId", it) }
    }
}
