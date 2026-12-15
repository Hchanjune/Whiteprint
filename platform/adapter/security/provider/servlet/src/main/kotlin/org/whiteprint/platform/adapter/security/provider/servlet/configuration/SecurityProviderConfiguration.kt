package org.whiteprint.platform.adapter.security.provider.servlet.configuration

import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.crypto.factory.PasswordEncoderFactories
import org.springframework.security.crypto.password.PasswordEncoder
import org.whiteprint.platform.adapter.security.provider.servlet.key.RefreshTokenVerificationKeyResolverImpl
import org.whiteprint.platform.core.kernel.serializer.Serializer
import org.whiteprint.platform.core.kms.service.KeyMaterialProvider
import org.whiteprint.platform.core.security.policy.TokenPolicy
import org.whiteprint.platform.core.security.provider.AccessTokenSigner
import org.whiteprint.platform.core.security.provider.RefreshTokenSigner
import org.whiteprint.platform.core.security.provider.TokenProvider
import org.whiteprint.platform.core.security.verifier.RefreshTokenVerificationKeyResolver
import org.whiteprint.platform.core.security.verifier.RefreshTokenVerifier
import org.whiteprint.platform.core.security.verifier.RevocationChecker
import org.whiteprint.platform.infra.security.jwt.provider.JwtTokenProvider
import org.whiteprint.platform.infra.security.jwt.verifier.JwtRefreshTokenVerifier

@Configuration
class SecurityProviderConfiguration(
    private val properties: SecurityProviderConfigurationProperties,
    private val keyPolicyProperties: SecurityProviderKeyPolicyConfigurationProperties,
) {

    @Bean
    fun passwordEncoder(): PasswordEncoder {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder()
    }


    @Bean
    fun tokenProvider(
        serializer: Serializer,
        @Qualifier("providerAccessTokenSigner") accessTokenSigner: AccessTokenSigner,
        @Qualifier("providerRefreshTokenSigner") refreshTokenSigner: RefreshTokenSigner
    ): TokenProvider {
        return JwtTokenProvider(
            serializer = serializer,
            policy = TokenPolicy(
                accessTokenPolicy = TokenPolicy.AccessTokenPolicy(
                    issuer = properties.accessTokenPolicy.issuer,
                    expirationSeconds = properties.accessTokenPolicy.expirationSeconds,
                ),
                refreshTokenPolicy = TokenPolicy.RefreshTokenPolicy(
                    issuer = properties.refreshTokenPolicy.issuer,
                    expirationSeconds = properties.refreshTokenPolicy.expirationSeconds,
                    cookieHeader = properties.refreshTokenPolicy.cookieHeader
                )
            ),
            accessTokenSigner = accessTokenSigner,
            refreshTokenSigner = refreshTokenSigner
        )
    }

    @Bean("providerRefreshTokenVerificationKeyResolver")
    fun refreshTokenVerificationKeyResolver(
        keyMaterialProvider: KeyMaterialProvider
    ): RefreshTokenVerificationKeyResolver =
        RefreshTokenVerificationKeyResolverImpl(
            keyMaterialProvider = keyMaterialProvider,
        )

    @Bean
    fun refreshTokenVerifier(
        serializer: Serializer,
        @Qualifier("providerRefreshTokenVerificationKeyResolver") refreshTokenVerificationKeyResolver: RefreshTokenVerificationKeyResolver,
        revocationChecker: RevocationChecker,
    ): RefreshTokenVerifier =
            JwtRefreshTokenVerifier(
                // 발급(서명)과 같은 별칭 — 다른 키로 서명된 토큰(access 토큰 등)은 refresh 로 받지 않는다
                keyAlias = keyPolicyProperties.refreshToken.keyAlias,
                // 이 서비스가 직접 발급한 refresh 토큰만 받는다 — 발급자도 발급 설정과 같은 값
                expectedIssuers = listOf(properties.refreshTokenPolicy.issuer),
                serializer = serializer,
                keyResolver = refreshTokenVerificationKeyResolver,
                revocationChecker = revocationChecker,
            )

}