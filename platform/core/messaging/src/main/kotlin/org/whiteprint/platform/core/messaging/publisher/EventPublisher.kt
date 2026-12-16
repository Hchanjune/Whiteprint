package org.whiteprint.platform.core.messaging.publisher

import org.whiteprint.platform.core.messaging.model.EventEnvelope
import java.util.concurrent.CompletableFuture

interface EventPublisher {

    /**
     * 이벤트를 내보내고 **전달 결과**를 돌려준다.
     *
     * - 정상 완료 = 전달이 확인됨(외부: 브로커 ack, 내부: 리스너가 예외 없이 끝남).
     * - 예외 완료 = 전달 실패. 호출 중 난 예외도 던지지 않고 실패한 future 로 돌려준다.
     *
     * 호출측(아웃박스 폴러)은 이 결과가 정상 완료된 뒤에만 PUBLISHED 로 표시한다.
     * 결과를 확인하지 않고 버리면 전달 실패가 조용히 유실된다.
     */
    fun publish(envelope: EventEnvelope): CompletableFuture<Void?>

}
