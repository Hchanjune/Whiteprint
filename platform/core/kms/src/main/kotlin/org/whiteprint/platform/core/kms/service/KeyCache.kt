package org.whiteprint.platform.core.kms.service

import org.whiteprint.platform.core.kms.model.KeyBundle
import org.whiteprint.platform.core.kms.model.KeyId
import org.whiteprint.platform.core.kms.model.KeySide

interface KeyCache {
    fun getBundle(keyId: KeyId, side: KeySide): KeyBundle?
    fun putBundle(side: KeySide, bundle: KeyBundle)

    /**
     * "없는 키" 기억(네거티브 캐시). 토큰 kid·ver 처럼 바깥 입력으로 들어온 없는 키를 매번 KMS 에 묻지 않게 한다.
     * 기본 구현은 아무것도 기억하지 않는다(예전 동작) — 짧게 기억하는 구현은 [isMissing] 이 정해진 시간 동안만 true 다.
     */
    fun isMissing(keyId: KeyId, side: KeySide): Boolean = false
    fun putMissing(keyId: KeyId, side: KeySide) {}

    fun evict(keyId: KeyId)
    fun clear()
}