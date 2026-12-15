package org.whiteprint.platform.adapter.security.verifier.servlet.configuration

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("adapter.security.verifier")
data class SecurityVerifierConfigurationProperties(
    var policy: AccessTokenVerifierPolicy = AccessTokenVerifierPolicy(),
    var permittedEntryPoints: MutableList<Rule> = mutableListOf(),
) {

    data class AccessTokenVerifierPolicy(
        var keyAlias: String = "access-token-sig",
        /** 필수. 토큰 iss 가 이 중 하나여야 한다. 기본값이 없다 — 비어 있으면 검증기 생성에서 기동이 멈춘다. */
        var expectedIssuers: List<String> = emptyList(),
        var headerName: String = "Authorization",
        var scheme: String = "Bearer",
        var revocation: Revocation = Revocation()
    )

    data class Revocation(
        /**
         * RefreshToken Exp Recommended Longer, The Safer
         */
        var accountRevocationMillis: Long = 604800000,
    )

    data class Rule(
        var path: String = "",
        var method: String = "",
    )
}