package org.whiteprint.platform.adapter.identifier

import org.apache.commons.logging.Log
import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.boot.logging.DeferredLogFactory
import org.springframework.core.env.ConfigurableEnvironment
import org.whiteprint.platform.adapter.identifier.lease.LeasedNodeId
import org.whiteprint.platform.core.kernel.identifier.TsidGenerator

/**
 * 이 인스턴스의 노드 번호를 [TsidGenerator] 에 심는다.
 *
 * **[EnvironmentPostProcessor] 인 이유는 시점 때문이다.** 빈 생성보다 먼저 돌아야 한다 —
 * 자동설정이나 `@PostConstruct` 로 하면 그보다 앞서 id 를 만드는 빈이 하나라도 있을 때
 * 그 빈만 조용히 노드 0 으로 발급받는다. 여기서 하면 그 창이 없다.
 *
 * ```yaml
 * platform:
 *   identifier:
 *     service-id: 7      # 필수. 서비스마다 고유. 배정표는 레포 문서로 관리한다.
 *     instance-id: 0     # 선택. 주면 그 값으로 고정(로컬·테스트). 안 주면 부팅 때 임차한다.
 *     required: true     # 기본값. false 면 service-id 미설정을 허용한다(전환기용).
 *     lease:
 *       enabled: true    # 기본값. false 면 임차 없이 인스턴스 0 으로 돈다.
 * ```
 *
 * 값은 스프링 `Environment` 에서 읽으므로 yaml·환경변수·시스템 프로퍼티가 모두 통한다.
 *
 * ## 노드 번호가 두 조각인 이유
 *
 * ```
 * node(10) = service(6, 정적)  |  instance(4, 부팅 시 임차)
 *            64개 서비스           서비스당 16 인스턴스
 * ```
 *
 * 스케일되는 것은 인스턴스지 서비스가 아니다 — 서비스마다 이미지도 설정도 다르므로 번호를 yaml 에 박아도 되고,
 * 같은 이미지로 여러 개 뜨는 인스턴스만 실행 시점에 구분되면 된다.
 *
 * ## 인스턴스 번호가 정해지는 세 가지 길
 *
 * 1. **`instance-id` 를 직접 준 경우** — 그 값으로 여기서 바로 고정한다. 임차하지 않는다.
 * 2. **안 준 경우(기본) = 임차** — 이 시점에는 저장소(DB 등)가 아직 없으므로 번호를 정할 수 없다.
 *    대신 생성기를 **"임차 전에는 발급 불가"** 상태로 돌려놓는다([LeasedNodeId]). 컨텍스트가 뜨면서
 *    `InstanceLeaseBootstrap` 이 등록한 빈이 가장 먼저 슬롯을 잡고, 그때부터 id 가 나온다.
 *    그 전에 id 를 만들려는 코드는 노드 0 을 받는 게 아니라 예외를 받는다.
 * 3. **`lease.enabled=false`** — 임차 없이 인스턴스 0. 여러 개 띄우면 id 가 겹친다.
 *
 * ⚠ 밀리초당 시퀀스는 프로세스 안에서만 유일하므로, 같은 노드 번호를 쓰는 두 인스턴스는 같은 밀리초에
 * **같은 id 를 만든다**(확률이 아니라 확정이다). 그래서 부팅 로그에 해석된 번호를 남긴다.
 */
class TsidNodeIdEnvironmentPostProcessor(
    logFactory: DeferredLogFactory,
) : EnvironmentPostProcessor {

    private val log: Log = logFactory.getLog(TsidNodeIdEnvironmentPostProcessor::class.java)

    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        val serviceId = resolveServiceId(environment) ?: return
        val instanceId = IdentifierSettings.instanceId(environment)

        if (instanceId != null) {
            val nodeId = IdentifierSettings.nodeId(serviceId, instanceId)
            TsidGenerator.configure(nodeId)
            log.info(
                "식별자 노드 번호 = $nodeId (service=$serviceId, instance=$instanceId). " +
                    "${IdentifierSettings.INSTANCE_ID_PROPERTY} 로 고정했다 — 임차하지 않는다."
            )
            return
        }

        if (!IdentifierSettings.leaseEnabled(environment)) {
            val nodeId = IdentifierSettings.nodeId(serviceId, 0)
            TsidGenerator.configure(nodeId)
            log.warn(
                "식별자 노드 번호 = $nodeId (service=$serviceId, instance=0). " +
                    "${IdentifierSettings.LEASE_ENABLED_PROPERTY}=false 라 단일 인스턴스로 본다 — " +
                    "여러 인스턴스로 띄우면 id 가 겹친다."
            )
            return
        }

        // 임차 모드. 번호는 컨텍스트가 뜨면서 정해진다 — 그때까지 무인자 generate() 는 예외를 던진다.
        TsidGenerator.configure(LeasedNodeId)
    }

    /** 미설정이고 `required` 가 참이면 기동을 막는다. 거짓이면 설정을 건너뛴다(노드 0 유지). */
    private fun resolveServiceId(environment: ConfigurableEnvironment): Long? {
        val serviceId = IdentifierSettings.serviceId(environment)
        if (serviceId == null) {
            check(!IdentifierSettings.serviceIdRequired(environment)) {
                "${IdentifierSettings.SERVICE_ID_PROPERTY} 가 설정되지 않았다. 서비스마다 고유한 번호를 배정해야 " +
                    "서비스 간 식별자 충돌이 없다(0..${IdentifierSettings.MAX_SERVICE_ID}). " +
                    "전환기라 미설정을 허용하려면 ${IdentifierSettings.REQUIRED_PROPERTY}=false 로 둘 것."
            }
            log.warn("${IdentifierSettings.SERVICE_ID_PROPERTY} 가 없어 노드 0 으로 돈다 — 서비스 간 식별자가 겹칠 수 있다.")
        }
        return serviceId
    }
}
