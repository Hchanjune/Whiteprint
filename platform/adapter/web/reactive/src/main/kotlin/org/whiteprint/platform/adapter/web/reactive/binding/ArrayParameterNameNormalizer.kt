package org.whiteprint.platform.adapter.web.reactive.binding

/**
 * 배열·컬렉션 파라미터의 이름 표기를 하나로 맞춘다 — 클라이언트 직렬화 방식에 따라 같은 뜻이 여러 이름으로 온다.
 *
 * | 보낸 형식 | 예 | 결과 |
 * |---|---|---|
 * | 반복 | `racesIn=a&racesIn=b` | `racesIn = [a, b]` (그대로) |
 * | 빈 괄호 (axios 기본·PHP 식) | `racesIn[]=a&racesIn[]=b` | `racesIn = [a, b]` |
 * | 인덱스 (axios `indexes: true`) | `racesIn[1]=b&racesIn[0]=a` | `racesIn = [a, b]` (인덱스 순) |
 * | 혼합 | `racesIn=a&racesIn[]=b&racesIn[0]=c` | `racesIn = [a, b, c]` |
 *
 * 합치는 순서: 괄호 없는 이름·빈 괄호의 값(받은 순서) → 인덱스 값(인덱스 오름차순, 같은 인덱스는 받은 순서).
 *
 * 이름이 정확히 `xxx[]` 또는 `xxx[숫자]` 이고 `xxx` 에 괄호가 없을 때만 `xxx` 로 바꾼다. 그 밖의 이름은 건드리지 않는다:
 * - `items[0].name` — 객체 리스트 경로(괄호 뒤에 더 이어짐)
 * - `matrix[0][1]`, `items[0].tags[]` — 앞쪽에 이미 괄호가 있는 중첩 경로
 * - `meta[key]` — 숫자가 아닌 키(Map)
 *
 * 값은 바꾸지 않는다 — 쉼표 분리(`racesIn=a,b`) 등은 Spring 변환기가 그대로 한다.
 * 타입을 모르는 단계라 스칼라 필드에 `x[]=1` 이 와도 `x=1` 이 되고, 그 뒤는 일반 바인딩 규칙을 따른다.
 */
object ArrayParameterNameNormalizer {

    /** 인덱스로 받는 자릿수 상한 — 이보다 긴 숫자는 인덱스로 보지 않고 이름을 그대로 둔다. */
    private const val MAX_INDEX_DIGITS = 9

    /**
     * 정규화한 파라미터 맵을 돌려준다. 바꿀 이름이 없으면 [source] 를 그대로 돌려준다.
     * 이름 순서는 (정규화한 이름 기준) 처음 나온 순서를 따른다.
     */
    fun normalize(source: Map<String, List<String>>): Map<String, List<String>> {
        if (source.keys.none { parse(it) != null }) return source

        val buckets = LinkedHashMap<String, Bucket>()
        for ((name, values) in source) {
            val parsed = parse(name)
            when {
                parsed == null -> buckets.getOrPut(name, ::Bucket).unindexed += values
                parsed.index == null -> buckets.getOrPut(parsed.baseName, ::Bucket).unindexed += values
                else -> buckets.getOrPut(parsed.baseName, ::Bucket).indexed += parsed.index to values
            }
        }
        return buckets.mapValues { (_, bucket) ->
            // sortedBy 는 안정 정렬 — 같은 인덱스는 받은 순서가 유지된다
            bucket.unindexed + bucket.indexed.sortedBy { it.first }.flatMap { it.second }
        }
    }

    private fun parse(name: String): Parsed? {
        if (!name.endsWith("]")) return null
        val open = name.lastIndexOf('[')
        if (open <= 0) return null
        val baseName = name.substring(0, open)
        if (baseName.any { it == '[' || it == ']' }) return null
        val inner = name.substring(open + 1, name.length - 1)
        if (inner.isEmpty()) return Parsed(baseName, null)
        if (inner.length > MAX_INDEX_DIGITS || inner.any { it !in '0'..'9' }) return null
        return Parsed(baseName, inner.toInt())
    }

    private class Parsed(val baseName: String, val index: Int?)

    private class Bucket {
        val unindexed = ArrayList<String>()
        val indexed = ArrayList<Pair<Int, List<String>>>()
    }
}
