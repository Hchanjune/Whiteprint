package org.whiteprint.platform.adapter.identifier.lease

import org.whiteprint.platform.core.kernel.identifier.TsidGenerator

/**
 * [TsidGenerator] 가 id 를 만들 때마다 물어보는 노드 번호 공급자 — 지금 활성인 [InstanceLease] 에 넘긴다.
 *
 * 환경 후처리기가 **빈 생성 전에** 이걸 생성기에 심어 둔다. 그래서 임차가 끝나기 전에 id 를 만들려는 빈이 있으면
 * 조용히 노드 0 을 받는 대신 [IdentifierUnavailableException] 으로 **바로 실패한다.**
 *
 * 프로세스 전역이다([TsidGenerator] 가 전역이라서). 보통은 임차가 하나지만, 한 JVM 에 컨텍스트가 여럿 뜨는 경우
 * (테스트의 컨텍스트 캐시 등)에는 가장 나중에 활성화된 임차를 쓰고, 그것이 닫히면 남아 있는 것으로 돌아간다.
 */
internal object LeasedNodeId : TsidGenerator.NodeIdSource {

    private val leases = ArrayList<InstanceLease>()

    @Volatile
    private var active: InstanceLease? = null

    override fun current(): Long {
        val lease = active ?: throw IdentifierUnavailableException(
            "인스턴스 번호를 아직 임차하지 못했다 — 임차 전에는 id 를 발급할 수 없다. " +
                "빈 초기화 중에 id 를 만드는 빈이 있다면 임차 빈(${InstanceLeaseBootstrap.BEAN_NAME})에 " +
                "@DependsOn 으로 순서를 걸 것."
        )
        return lease.nodeId()
    }

    @Synchronized
    fun activate(lease: InstanceLease) {
        leases.remove(lease)
        leases.add(lease)
        active = lease
    }

    @Synchronized
    fun deactivate(lease: InstanceLease) {
        leases.remove(lease)
        active = leases.lastOrNull()
    }
}
