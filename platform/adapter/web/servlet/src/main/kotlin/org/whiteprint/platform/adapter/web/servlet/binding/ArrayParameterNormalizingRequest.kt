package org.whiteprint.platform.adapter.web.servlet.binding

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import java.util.Collections
import java.util.Enumeration

/**
 * 파라미터 이름을 [ArrayParameterNameNormalizer] 로 정규화해 보여주는 요청.
 *
 * 바뀌는 것은 파라미터 조회(`getParameter*`)뿐이다 — `getQueryString`·`getRequestURI`·`getRequestURL` 은 원본 그대로다.
 * 서블릿 파라미터는 쿼리 문자열과 폼 본문(`application/x-www-form-urlencoded`·multipart 필드)을 합친 것이라 둘 다 정규화된다.
 *
 * 정규화는 파라미터를 처음 읽을 때 한 번 한다(필터 시점에 본문을 미리 읽지 않는다).
 * 정규화로 사라진 원래 이름(`racesIn[]`)을 그 이름 그대로 조회하면 원본 값을 돌려준다 —
 * `@RequestParam("ids[]")` 처럼 괄호 이름을 직접 선언한 기존 코드가 깨지지 않게. 이름 목록·맵에는 정규화한 이름만 나온다.
 */
class ArrayParameterNormalizingRequest(request: HttpServletRequest) : HttpServletRequestWrapper(request) {

    private val normalized: Map<String, Array<String>> by lazy(LazyThreadSafetyMode.NONE) {
        val source: Map<String, Array<String>> = super.getParameterMap()
        val listed = LinkedHashMap<String, List<String>>(source.size)
        source.forEach { (name, values) -> listed[name] = values.asList() }
        val result = ArrayParameterNameNormalizer.normalize(listed)
        if (result === listed) source else result.mapValues { it.value.toTypedArray() }
    }

    override fun getParameter(name: String?): String? {
        val values = normalized[name] ?: return super.getParameter(name)
        return values.firstOrNull()
    }

    override fun getParameterValues(name: String?): Array<String>? =
        normalized[name]?.clone() ?: super.getParameterValues(name)

    override fun getParameterNames(): Enumeration<String> = Collections.enumeration(normalized.keys)

    override fun getParameterMap(): Map<String, Array<String>> = Collections.unmodifiableMap(normalized)
}
