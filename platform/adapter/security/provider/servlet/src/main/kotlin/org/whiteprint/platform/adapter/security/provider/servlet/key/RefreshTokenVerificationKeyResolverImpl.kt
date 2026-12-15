package org.whiteprint.platform.adapter.security.provider.servlet.key

import org.whiteprint.platform.core.kms.model.KeyId
import org.whiteprint.platform.core.kms.model.KeySide
import org.whiteprint.platform.core.kms.policy.KmsException
import org.whiteprint.platform.core.kms.policy.KmsPolicy
import org.whiteprint.platform.core.kms.service.KeyMaterialProvider
import org.whiteprint.platform.core.security.policy.SecurityException
import org.whiteprint.platform.core.security.policy.SecurityPolicy
import org.whiteprint.platform.core.security.model.RefreshTokenVerificationKey
import org.whiteprint.platform.core.security.verifier.RefreshTokenVerificationKeyResolver

class RefreshTokenVerificationKeyResolverImpl(
    private val keyMaterialProvider: KeyMaterialProvider,
): RefreshTokenVerificationKeyResolver {

    override fun resolve(keyAlias: String, keyVersion: String?): RefreshTokenVerificationKey {
        // 토큰의 kid·ver 가 가리키는 키가 KMS 에 없으면 클라이언트가 보낸 토큰이 잘못된 것이다 — 401(TOKEN_INVALID).
        // 그 밖의 KMS 오류(Vault 연결 실패·응답 이상 등)는 그대로 올려 서버 오류(TOKEN_VERIFICATION_INTERNAL_ERROR)로 남긴다.
        val bundle = try {
            keyMaterialProvider.getKeyBundle(
                keyId = KeyId(keyAlias, keyVersion),
                side = KeySide.PUBLIC
            )
        } catch (exception: KmsException) {
            if (exception.policy == KmsPolicy.KEY_NOT_FOUND) {
                throw SecurityException(SecurityPolicy.TOKEN_INVALID)
            }
            throw exception
        }

        val publicKey = bundle.material?.toPublicKey()
            ?: throw SecurityException(SecurityPolicy.TOKEN_INVALID)

        return RefreshTokenVerificationKey(
            keyAlias = keyAlias,
            keyVersion = keyVersion,
            verifyKey = publicKey,
        )
    }

}