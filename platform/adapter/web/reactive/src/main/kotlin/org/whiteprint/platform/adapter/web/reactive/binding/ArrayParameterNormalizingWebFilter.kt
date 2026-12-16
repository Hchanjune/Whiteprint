package org.whiteprint.platform.adapter.web.reactive.binding

import org.springframework.core.Ordered
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono

/**
 * 배열 쿼리 파라미터 이름(`x[]`·`x[0]`)을 `x` 로 정규화한 요청으로 바꿔 넘긴다 — 규칙은 [ArrayParameterNameNormalizer].
 *
 * 컨트롤러 바인딩(`@ModelAttribute`·`@RequestParam`)이 보는 쿼리 파라미터만 바뀌고 원본 URI·쿼리 문자열은 그대로다.
 * 보안 필터(순서 -100) 뒤에서 돈다 — 그 앞의 필터는 원본 파라미터를 본다.
 * `adapter.web.binding.normalize-array-parameter-names=false` 로 끈다(기본 켜짐).
 */
class ArrayParameterNormalizingWebFilter : WebFilter, Ordered {

    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        // 쿼리 문자열이 없으면 감쌀 것이 없다
        if (exchange.request.uri.rawQuery.isNullOrEmpty()) return chain.filter(exchange)
        return chain.filter(exchange.mutate().request(ArrayParameterNormalizingRequest(exchange.request)).build())
    }
}
