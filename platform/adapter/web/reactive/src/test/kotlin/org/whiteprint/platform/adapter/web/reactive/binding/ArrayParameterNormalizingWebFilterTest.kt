package org.whiteprint.platform.adapter.web.reactive.binding

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.whiteprint.platform.adapter.web.reactive.configurations.AutoConfiguration
import java.net.URI

/**
 * 배열 쿼리 파라미터의 여러 표기(`x=a&x=b` · `x=a,b` · `x[]=a` · `x[0]=a` · 혼합)가 실제 컨트롤러 바인딩에서 같은 값이 되는지 확인한다.
 */
class ArrayParameterNormalizingWebFilterTest {

    data class Item(val name: String? = null)

    /** Episode 의 파라미터 객체와 같은 모양 — 기본값 있는 data class 를 `@ModelAttribute` 로 받는다(생성자 바인딩). */
    data class SearchParameter(
        val racesIn: Set<String>? = null,
        val idsIn: List<Long>? = null,
        val size: Int = 20,
        val name: String? = null,
        val items: List<Item>? = null,
    )

    @RestController
    class SearchController {
        @GetMapping("/search", produces = ["text/plain;charset=UTF-8"])
        fun search(@ModelAttribute params: SearchParameter): String = params.toString()

        @PostMapping("/search", produces = ["text/plain;charset=UTF-8"])
        fun searchByForm(@ModelAttribute params: SearchParameter): String = params.toString()

        @GetMapping("/request-param")
        fun requestParam(@RequestParam racesIn: List<String>): String = racesIn.toString()

        @GetMapping("/legacy")
        fun legacy(@RequestParam("ids[]") ids: List<String>): String = ids.toString()

        @GetMapping("/query-string")
        fun queryString(request: ServerHttpRequest): String = "${request.uri.rawQuery}|${request.queryParams.keys}"
    }

    private val normalizing: WebTestClient = WebTestClient.bindToController(SearchController())
        .webFilter<WebTestClient.ControllerSpec>(ArrayParameterNormalizingWebFilter())
        .build()

    private val plain: WebTestClient = WebTestClient.bindToController(SearchController()).build()

    private fun WebTestClient.body(uri: String): String =
        get().uri(URI.create(uri)).exchange()
            .expectStatus().isOk
            .expectBody(String::class.java).returnResult().responseBody!!

    private fun search(query: String): String = normalizing.body("/search?$query")

    private val expected = SearchParameter(racesIn = linkedSetOf("a", "b")).toString()

    @Test
    @DisplayName("형식 1 반복: racesIn=a&racesIn=b")
    fun repeated() {
        assertEquals(expected, search("racesIn=a&racesIn=b"))
    }

    @Test
    @DisplayName("형식 2 쉼표: racesIn=a,b")
    fun commaSeparated() {
        assertEquals(expected, search("racesIn=a,b"))
    }

    @Test
    @DisplayName("형식 3 빈 괄호: racesIn[]=a&racesIn[]=b")
    fun emptyBrackets() {
        assertEquals(expected, search("racesIn%5B%5D=a&racesIn%5B%5D=b"))
        // 값 하나짜리도 컬렉션으로
        assertEquals(SearchParameter(racesIn = setOf("a")).toString(), search("racesIn%5B%5D=a"))
    }

    @Test
    @DisplayName("형식 4 인덱스: racesIn[1]=b&racesIn[0]=a — 인덱스 순서대로")
    fun indexed() {
        assertEquals(expected, search("racesIn%5B0%5D=a&racesIn%5B1%5D=b"))
        assertEquals(expected, search("racesIn%5B1%5D=b&racesIn%5B0%5D=a"))
        assertEquals(
            SearchParameter(idsIn = listOf(1, 2, 3)).toString(),
            search("idsIn%5B2%5D=3&idsIn%5B0%5D=1&idsIn%5B1%5D=2"),
        )
    }

    @Test
    @DisplayName("형식 5 혼합: racesIn=a&racesIn[]=b 는 합친다")
    fun mixed() {
        assertEquals(expected, search("racesIn=a&racesIn%5B%5D=b"))
        assertEquals(
            SearchParameter(racesIn = linkedSetOf("a", "b", "c")).toString(),
            search("racesIn%5B0%5D=c&racesIn=a&racesIn%5B%5D=b"),
        )
    }

    @Test
    @DisplayName("인코딩하지 않은 괄호·한글 값도 같은 것으로 받는다")
    fun rawBracketsAndKorean() {
        // java.net.URI 는 날 괄호를 받지 않으므로 UriBuilder 로 보낸다
        val raw = normalizing.get().uri { it.path("/search").query("racesIn[]=a&racesIn[]=b").build() }
            .exchange().expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody
        assertEquals(expected, raw)
        assertEquals(
            SearchParameter(racesIn = linkedSetOf("도깨비", "여성")).toString(),
            search("racesIn%5B%5D=%EB%8F%84%EA%B9%A8%EB%B9%84&racesIn%5B%5D=%EC%97%AC%EC%84%B1"),
        )
    }

    @Test
    @DisplayName("중첩 경로(items[0].name)는 그대로 — 객체 리스트 바인딩이 필터 유무와 같다")
    fun nestedPathUntouched() {
        assertEquals(
            SearchParameter(racesIn = setOf("a"), items = listOf(Item("x"), Item("y"))).toString(),
            search("items%5B0%5D.name=x&items%5B1%5D.name=y&racesIn%5B%5D=a"),
        )
        // 필터가 없어도 items 는 같은 값 — 필터가 바꾼 것은 racesIn 뿐
        assertEquals(
            SearchParameter(items = listOf(Item("x"), Item("y"))).toString(),
            plain.body("/search?items%5B0%5D.name=x&items%5B1%5D.name=y"),
        )
    }

    @Test
    @DisplayName("스칼라 필드에 size[]=5 — 정규화 뒤 일반 바인딩 규칙(값 하나면 그대로 묶인다)")
    fun scalarField() {
        assertEquals(SearchParameter(size = 5, name = "n").toString(), search("size%5B%5D=5&name%5B0%5D=n"))
    }

    @Test
    @DisplayName("@RequestParam 컬렉션도 같은 형식을 받는다")
    fun requestParam() {
        assertEquals("[a, b]", normalizing.body("/request-param?racesIn%5B%5D=a&racesIn%5B%5D=b"))
        assertEquals("[a, b]", normalizing.body("/request-param?racesIn%5B1%5D=b&racesIn%5B0%5D=a"))
    }

    @Test
    @DisplayName("괄호 이름을 직접 선언한 @RequestParam(\"ids[]\") 은 계속 동작한다")
    fun explicitBracketNameStillResolves() {
        assertEquals("[1, 2]", normalizing.body("/legacy?ids%5B%5D=1&ids%5B%5D=2"))
    }

    @Test
    @DisplayName("원본 쿼리 문자열은 바뀌지 않는다 — 파라미터 이름만 정규화")
    fun queryStringUnchanged() {
        assertEquals(
            "racesIn%5B%5D=a&racesIn%5B0%5D=b|[racesIn]",
            normalizing.body("/query-string?racesIn%5B%5D=a&racesIn%5B0%5D=b"),
        )
    }

    @Test
    @DisplayName("폼 본문은 대상이 아니다 — 쿼리 파라미터만 정규화")
    fun formBodyIsNotNormalized() {
        val body = normalizing.post().uri(URI.create("/search?racesIn%5B%5D=q"))
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .bodyValue("name=n")
            .exchange().expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody
        assertEquals(SearchParameter(racesIn = setOf("q"), name = "n").toString(), body)
    }

    @Test
    @DisplayName("필터가 없을 때(끄기)의 기준 동작 — 반복·쉼표는 필터 없이도 된다")
    fun withoutFilterBaseline() {
        assertEquals(expected, plain.body("/search?racesIn=a&racesIn=b"))
        assertEquals(expected, plain.body("/search?racesIn=a,b"))
        assertEquals(SearchParameter().toString(), plain.body("/search?racesIn%5B%5D=a&racesIn%5B%5D=b"))
    }

    @Test
    @DisplayName("자동 구성: 기본 켜짐, adapter.web.binding.normalize-array-parameter-names=false 면 등록되지 않는다")
    fun autoConfigurationToggle() {
        val runner = ReactiveWebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AutoConfiguration::class.java))
        runner.run { context -> assertTrue(context.containsBean("arrayParameterNormalizingWebFilter")) }
        runner.withPropertyValues("adapter.web.binding.normalize-array-parameter-names=true")
            .run { context -> assertTrue(context.containsBean("arrayParameterNormalizingWebFilter")) }
        runner.withPropertyValues("adapter.web.binding.normalize-array-parameter-names=false")
            .run { context -> assertFalse(context.containsBean("arrayParameterNormalizingWebFilter")) }
    }
}
