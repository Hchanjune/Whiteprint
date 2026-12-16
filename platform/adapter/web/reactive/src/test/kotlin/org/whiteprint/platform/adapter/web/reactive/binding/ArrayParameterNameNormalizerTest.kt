package org.whiteprint.platform.adapter.web.reactive.binding

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class ArrayParameterNameNormalizerTest {

    private fun normalize(vararg entries: Pair<String, List<String>>): Map<String, List<String>> =
        ArrayParameterNameNormalizer.normalize(linkedMapOf(*entries))

    @Test
    @DisplayName("빈 괄호·인덱스 이름은 괄호 없는 이름으로 합쳐진다 — 인덱스는 오름차순")
    fun mergesBracketForms() {
        assertEquals(mapOf("x" to listOf("a", "b")), normalize("x[]" to listOf("a", "b")))
        assertEquals(mapOf("x" to listOf("a", "b", "c")), normalize("x[2]" to listOf("c"), "x[0]" to listOf("a"), "x[1]" to listOf("b")))
        // 자릿수가 달라도 숫자로 비교한다
        assertEquals(mapOf("x" to listOf("a", "b")), normalize("x[10]" to listOf("b"), "x[9]" to listOf("a")))
    }

    @Test
    @DisplayName("혼합: 괄호 없는 값·빈 괄호 값(받은 순서) 다음에 인덱스 값")
    fun mergesMixedForms() {
        assertEquals(
            mapOf("x" to listOf("b", "a", "c", "d")),
            normalize("x[1]" to listOf("d"), "x[]" to listOf("b"), "x" to listOf("a"), "x[0]" to listOf("c")),
        )
    }

    @Test
    @DisplayName("이름 순서는 처음 나온 순서, 다른 이름은 그대로")
    fun keepsOtherNamesAndOrder() {
        val result = normalize("size" to listOf("5"), "x[]" to listOf("a"), "name" to listOf("n"), "x" to listOf("b"))
        assertEquals(listOf("size", "x", "name"), result.keys.toList())
        assertEquals(listOf("a", "b"), result["x"])
    }

    @Test
    @DisplayName("중첩 경로·Map 키·형식이 다른 이름은 건드리지 않는다 — 바꿀 것이 없으면 원본 맵 그대로")
    fun leavesOtherShapesUntouched() {
        val source = linkedMapOf(
            "items[0].name" to listOf("n"),
            "items[0].tags[]" to listOf("t"),
            "matrix[0][1]" to listOf("m"),
            "meta[key]" to listOf("v"),
            "meta[-1]" to listOf("v"),
            "x[1234567890]" to listOf("v"),
            "[]" to listOf("v"),
            "x]" to listOf("v"),
            "plain" to listOf("v"),
        )
        assertSame(source, ArrayParameterNameNormalizer.normalize(source))
    }

    @Test
    @DisplayName("점 경로의 끝 괄호는 정규화한다 — filter.tags[] → filter.tags")
    fun normalizesLeafOfDottedPath() {
        assertEquals(mapOf("filter.tags" to listOf("a", "b")), normalize("filter.tags[]" to listOf("a"), "filter.tags[0]" to listOf("b")))
    }
}
