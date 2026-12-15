package org.whiteprint.platform.infra.kms.vault

import org.springframework.vault.core.VaultOperations
import org.springframework.vault.support.VaultTransitKey
import org.whiteprint.platform.core.kms.model.KeyBundle
import org.whiteprint.platform.core.kms.model.KeyId
import org.whiteprint.platform.core.kms.model.KeyMaterial
import org.whiteprint.platform.core.kms.model.KeySide
import org.whiteprint.platform.core.kms.model.toKeyType
import org.whiteprint.platform.core.kms.policy.KmsException
import org.whiteprint.platform.core.kms.policy.KmsPolicy
import org.whiteprint.platform.core.kms.service.KeyCache
import org.whiteprint.platform.core.kms.service.KeyMaterialProvider
import java.util.Base64

class VaultKeyMaterialProvider(
    private val vaultOperations: VaultOperations,
    private val keyCache: KeyCache,
    private val transitPath: String
) : KeyMaterialProvider {

    override fun getKeyBundle(
        keyId: KeyId,
        side: KeySide
    ): KeyBundle {
        keyCache.getBundle(keyId, side)?.let { return it }
        // 방금 없다고 확인한 키는 기억하는 동안 Vault 에 다시 묻지 않는다(없는 kid·ver 를 반복해 보내는 요청 대비)
        if (keyCache.isMissing(keyId, side)) throw keyNotFound(keyId)
        val bundle = try {
            fetchFromVault(keyId, side)
        } catch (exception: KmsException) {
            if (exception.policy == KmsPolicy.KEY_NOT_FOUND) keyCache.putMissing(keyId, side)
            throw exception
        }
        keyCache.putBundle(side, bundle)
        return bundle
    }

    private fun keyNotFound(keyId: KeyId) = KmsException(
        policy = KmsPolicy.KEY_NOT_FOUND,
        attributes = mapOf(
            "keyId" to keyId.alias,
            "version" to keyId.version.toString()
        )
    )

    private fun fetchFromVault(keyId: KeyId, side: KeySide): KeyBundle {
        // Vault 는 없는 키를 404 로 답하고 Spring Vault 는 그걸 null 로 돌려준다 — "없음"이지 외부 장애(KMS_EXTERNAL_ERROR)가 아니다.
        // (토큰의 kid 가 없는 키를 가리킬 때 검증기 쪽 리졸버가 이 KEY_NOT_FOUND 를 보고 401 로 바꾼다. 연결 실패 등은 VaultException 으로 따로 올라온다)
        val response = vaultOperations.opsForTransit(transitPath).getKey(keyId.alias)
            ?: throw keyNotFound(keyId)

        val metadata = response.toKeyMetadata(keyId)

        val material = when (side) {
            KeySide.PUBLIC -> extractPublicKey(keyId, response)
            KeySide.SECRET -> extractSecretKey(keyId, response)
            KeySide.PRIVATE -> throw KmsException(
                policy = KmsPolicy.KMS_NOT_SUPPORTED,
                attributes = mapOf(
                    "reason" to "Private key export is not allowed"
                )
            )
        }

        return KeyBundle(material, metadata)
    }

    private fun extractPublicKey(keyId: KeyId, response: VaultTransitKey): KeyMaterial {
        val targetVersion = keyId.version ?: response.latestVersion.toString()

        // 키는 있는데 그 버전이 없거나, 공개키가 없는 키(대칭키는 버전 값이 생성 시각뿐이다)면 공개키가 "없음"이다(KEY_NOT_FOUND)
        val versionData = response.keys[targetVersion] as? Map<*, *>
            ?: throw KmsException(
                policy = KmsPolicy.KEY_NOT_FOUND,
                attributes = mapOf("keyId" to keyId.alias, "version" to targetVersion)
            )

        val pemContent = versionData["public_key"] as? String
            ?: throw KmsException(
                policy = KmsPolicy.KEY_NOT_FOUND,
                attributes = mapOf("reason" to "Public key material missing for version $targetVersion")
            )

        return KeyMaterial(
            keyId = KeyId(keyId.alias, targetVersion),
            type = response.type.toKeyType(),
            side = KeySide.PUBLIC,
            encoded = decodePemToDer(pemContent)
        )
    }

    private fun extractSecretKey(keyId: KeyId, response: VaultTransitKey): KeyMaterial {
        if (!response.isExportable) {
            throw KmsException(
                policy = KmsPolicy.KMS_NOT_SUPPORTED,
                attributes = mapOf(
                    "alias" to keyId.alias,
                    "reason" to "Key is not exportable. Check Vault transit key configuration."
                )
            )
        }

        val targetVersion = keyId.version ?: response.latestVersion.toString()

        val versionData = response.keys[targetVersion] as? Map<*, *>
            ?: throw KmsException(
                policy = KmsPolicy.KMS_EXTERNAL_ERROR,
                attributes = mapOf("reason" to "Version $targetVersion not found for key ${keyId.alias}")
            )

        val rawSecret = versionData["key"] as? String
            ?: throw KmsException(
                policy = KmsPolicy.KEY_NOT_FOUND,
                attributes = mapOf(
                    "alias" to keyId.alias,
                    "version" to targetVersion,
                    "reason" to "Secret key material is missing in response despite exportable=true"
                )
            )

        return KeyMaterial(
            keyId = KeyId(keyId.alias, targetVersion),
            type = response.type.toKeyType(),
            side = KeySide.SECRET,
            encoded = try {
                Base64.getDecoder().decode(rawSecret)
            } catch (e: IllegalArgumentException) {
                throw KmsException(KmsPolicy.KMS_EXTERNAL_ERROR, mapOf("reason" to "Invalid Base64 in secret key"))
            }
        )
    }

    private fun decodePemToDer(pem: String): ByteArray {
        val cleanPem = pem
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace("\\s".toRegex(), "")

        return try {
            Base64.getDecoder().decode(cleanPem)
        } catch (e: IllegalArgumentException) {
            throw KmsException(
                policy = KmsPolicy.KMS_EXTERNAL_ERROR,
                attributes = mapOf("reason" to "Invalid Base64 encoding in public key")
            )
        }
    }

}