package org.whiteprint.platform.adapter.web.reactive.binding

import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.http.server.reactive.ServerHttpRequestDecorator
import org.springframework.util.MultiValueMap

/**
 * 쿼리 파라미터 이름을 [ArrayParameterNameNormalizer] 로 정규화해 보여주는 요청.
 *
 * 바뀌는 것은 `getQueryParams` 뿐이다 — `getURI`(원본 쿼리 문자열 포함)·`getPath` 는 그대로다.
 * 폼 본문(`exchange.formData`)은 건드리지 않는다 — 쿼리 파라미터만 대상이다.
 * 정규화는 쿼리 파라미터를 처음 읽을 때 한 번 한다.
 */
class ArrayParameterNormalizingRequest(delegate: ServerHttpRequest) : ServerHttpRequestDecorator(delegate) {

    private val normalized: MultiValueMap<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val source = super.getQueryParams()
        val result = ArrayParameterNameNormalizer.normalize(source)
        if (result === source) source else NormalizedQueryParams(result, source)
    }

    override fun getQueryParams(): MultiValueMap<String, String> = normalized
}
