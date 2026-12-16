package org.whiteprint.platform.adapter.web.servlet.configurations

import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.Ordered
import org.springframework.format.FormatterRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.whiteprint.platform.adapter.web.servlet.binding.ArrayParameterNormalizingFilter
import org.whiteprint.platform.adapter.web.servlet.binding.CursorDirectionConverter
import org.whiteprint.platform.adapter.web.servlet.binding.SortDirectionConverter
import org.whiteprint.platform.adapter.web.servlet.binding.SortableFieldConverterFactory
import org.whiteprint.platform.adapter.web.servlet.request.ClientContextResolver

@AutoConfiguration
@Import(
    PlatformExceptionHandler::class
)
class AutoConfiguration {

    @Bean
    fun clientContextResolver(): ClientContextResolver = ClientContextResolver()

    /** projection query 파라미터(sortBy/sortDirection/direction)의 wire name 바인딩. */
    @Bean
    fun projectionQueryBindingConfigurer(): WebMvcConfigurer = object : WebMvcConfigurer {
        override fun addFormatters(registry: FormatterRegistry) {
            registry.addConverterFactory(SortableFieldConverterFactory())
            registry.addConverter(SortDirectionConverter())
            registry.addConverter(CursorDirectionConverter())
        }
    }

    /**
     * 배열 파라미터 이름(`x[]`·`x[0]`)을 `x` 로 정규화 — axios 등 클라이언트 직렬화 형식 수용.
     * 보안 필터 체인(순서 -100) 뒤에서 돈다 — 그 앞의 필터는 원본 파라미터를 본다.
     */
    @Bean
    @ConditionalOnProperty(
        prefix = "adapter.web.binding",
        name = ["normalize-array-parameter-names"],
        havingValue = "true",
        matchIfMissing = true,
    )
    fun arrayParameterNormalizingFilter(): FilterRegistrationBean<ArrayParameterNormalizingFilter> =
        FilterRegistrationBean(ArrayParameterNormalizingFilter()).apply {
            order = Ordered.LOWEST_PRECEDENCE
        }

}
