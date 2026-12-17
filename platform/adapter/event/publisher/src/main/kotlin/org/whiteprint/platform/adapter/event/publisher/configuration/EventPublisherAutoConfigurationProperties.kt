package org.whiteprint.platform.adapter.event.publisher.configuration

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "adapter.event.publisher")
data class EventPublisherAutoConfigurationProperties(
    var infrastructureImplementation: InfrastructureImplementation = InfrastructureImplementation.KAFKA,
    var claimTimeoutMillis: Long = 300_000L,
    /**
     * 한 배치의 전달 결과를 기다리는 최대 시간. 이 안에 결과가 오지 않은 이벤트는 FAILED 가 되어 재시도된다.
     * 브로커의 전송 제한 시간(Kafka `delivery.timeout.ms`, 기본 120초)보다 짧으면 기다리기를 그만둔 뒤에
     * 전송이 성공할 수 있다 — 그 경우 재시도가 같은 이벤트를 한 번 더 보내고, 소비측 인박스가 eventId 로 걸러낸다.
     */
    var publishTimeoutMillis: Long = 30_000L,
    var retry: Retry = Retry(),
) {
    /**
     * FAILED 가 된 아웃박스 행의 자동 재시도.
     * - [maxAttempts]: 총 시도 횟수 상한(첫 시도 포함). 이만큼 시도하고도 실패하면 DEAD 로 끝난다(ERROR 로그). 1 이면 재시도하지 않는다.
     *   재시도 대기(FAILED) 중에는 같은 파티션 키의 뒤 이벤트가 기다리고, DEAD 가 되면 그 이벤트를 건너뛰고 나간다.
     * - n 번째 시도가 실패한 뒤 대기 = [backoffMillis] × [backoffMultiplier]^(n-1), 최대 [maxBackoffMillis].
     *   기본값이면 30초 → 1분 → 2분 → 4분 → 8분 → 이후 10분씩, 모두 합쳐 약 55분 동안 다시 시도한다.
     */
    data class Retry(
        var maxAttempts: Int = 10,
        var backoffMillis: Long = 30_000L,
        var backoffMultiplier: Double = 2.0,
        var maxBackoffMillis: Long = 600_000L,
    )

    enum class InfrastructureImplementation {
        KAFKA
    }
}
