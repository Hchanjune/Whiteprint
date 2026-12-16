package org.whiteprint.platform.adapter.web.reactive.binding

import org.springframework.util.CollectionUtils
import org.springframework.util.LinkedMultiValueMap
import org.springframework.util.MultiValueMap

/**
 * 정규화한 쿼리 파라미터(읽기 전용).
 *
 * 정규화로 사라진 원래 이름(`racesIn[]`)을 그 이름 그대로 조회하면 원본 값을 돌려준다 —
 * `@RequestParam("ids[]")` 처럼 괄호 이름을 직접 선언한 기존 코드가 깨지지 않게. 이름 목록·순회에는 정규화한 이름만 나온다.
 */
class NormalizedQueryParams private constructor(
    private val normalized: MultiValueMap<String, String>,
    private val original: MultiValueMap<String, String>,
) : MultiValueMap<String, String> by normalized {

    constructor(normalized: Map<String, List<String>>, original: MultiValueMap<String, String>) : this(
        CollectionUtils.unmodifiableMultiValueMap(LinkedMultiValueMap(normalized)),
        original,
    )

    override fun get(key: String): List<String>? = normalized[key] ?: original[key]

    override fun getFirst(key: String): String? = get(key)?.firstOrNull()

    override fun containsKey(key: String): Boolean = normalized.containsKey(key) || original.containsKey(key)

    override fun equals(other: Any?): Boolean = normalized == other

    override fun hashCode(): Int = normalized.hashCode()

    override fun toString(): String = normalized.toString()
}
