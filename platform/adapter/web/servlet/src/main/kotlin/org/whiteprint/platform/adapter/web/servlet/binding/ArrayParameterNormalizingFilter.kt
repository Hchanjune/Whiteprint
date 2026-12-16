package org.whiteprint.platform.adapter.web.servlet.binding

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.filter.OncePerRequestFilter

/**
 * 배열 파라미터 이름(`x[]`·`x[0]`)을 `x` 로 정규화한 요청으로 감싸 넘긴다 — 규칙은 [ArrayParameterNameNormalizer].
 *
 * 컨트롤러 바인딩(`@ModelAttribute`·`@RequestParam`)이 보는 파라미터만 바뀌고 원본 URI·쿼리 문자열은 그대로다.
 * `adapter.web.binding.normalize-array-parameter-names=false` 로 끈다(기본 켜짐).
 */
class ArrayParameterNormalizingFilter : OncePerRequestFilter() {

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        filterChain.doFilter(ArrayParameterNormalizingRequest(request), response)
    }
}
