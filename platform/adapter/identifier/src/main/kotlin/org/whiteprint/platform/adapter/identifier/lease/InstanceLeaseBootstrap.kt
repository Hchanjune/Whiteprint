package org.whiteprint.platform.adapter.identifier.lease

import org.apache.commons.logging.LogFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.InitializingBean
import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor
import org.springframework.beans.factory.support.RootBeanDefinition
import org.springframework.boot.availability.AvailabilityChangeEvent
import org.springframework.boot.availability.ReadinessState
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.Environment
import org.springframework.util.ClassUtils
import org.whiteprint.platform.adapter.identifier.IdentifierSettings
import org.whiteprint.platform.core.kernel.identifier.TsidGenerator
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * 임차 모드일 때(`service-id` 있음 · `instance-id` 없음 · `lease.enabled` 참) 컨텍스트에 임차 빈을 등록한다.
 *
 * **자동설정이 아니라 [ApplicationContextInitializer] 인 이유는 순서다.** 여기서 등록한 정의는
 * 설정 클래스 스캔보다 먼저 들어가므로, 싱글턴을 만들 때 **애플리케이션의 다른 빈보다 먼저** 초기화된다.
 * (환경 후처리기가 이미 생성기를 "임차 전 = 발급 불가" 로 돌려놨으므로, 그보다 먼저 id 를 만드는 빈이 있으면
 * 조용히 틀린 번호를 받는 게 아니라 바로 실패한다.) 자동설정을 끈 컨텍스트에서도 동작한다.
 */
class InstanceLeaseBootstrap : ApplicationContextInitializer<ConfigurableApplicationContext> {

    override fun initialize(applicationContext: ConfigurableApplicationContext) {
        if (!IdentifierSettings.leaseMode(applicationContext.environment)) return

        applicationContext.addBeanFactoryPostProcessor(object : BeanDefinitionRegistryPostProcessor {
            override fun postProcessBeanDefinitionRegistry(registry: BeanDefinitionRegistry) {
                if (registry.containsBeanDefinition(BEAN_NAME)) return
                val definition = RootBeanDefinition(InstanceLeaseLifecycle::class.java) {
                    InstanceLeaseLifecycle(applicationContext)
                }
                // 전역 지연 초기화(spring.main.lazy-initialization)를 켜도 임차는 부팅 때 해야 한다.
                definition.isLazyInit = false
                registry.registerBeanDefinition(BEAN_NAME, definition)
            }

            override fun postProcessBeanFactory(beanFactory: ConfigurableListableBeanFactory) = Unit
        })
    }

    companion object {
        const val BEAN_NAME = "platformIdentifierInstanceLease"
    }
}

/**
 * 임차의 스프링 수명주기: 초기화 때 [InstanceLease.acquire], 주기적으로 [InstanceLease.heartbeat],
 * 종료 때 [InstanceLease.release]. 가장 먼저 만들어지므로 가장 나중에 닫힌다 — 다른 빈이 정리되는 동안에도 id 는 나온다.
 *
 * 저장소 선택(`platform.identifier.lease.store`, 기본 `auto`):
 * 1. [InstanceLeaseStore] 빈이 있으면 그것.
 * 2. `DataSource` 가 PostgreSQL 이면 [JdbcInstanceLeaseStore].
 * 3. `ReactiveMongoTemplate` / `MongoTemplate` 이 있으면 [MongoInstanceLeaseStore].
 * 4. `RedisConnectionFactory` 가 있으면 [RedisInstanceLeaseStore].
 * 5. 아무것도 없으면 인스턴스 0 으로 돈다(경고) — `lease.required=true` 면 기동 실패.
 *
 * 같은 종류의 빈이 여럿이면(주 빈 지정 없이) 고를 수 없으므로 건너뛴다 — 그때는 1번으로 직접 등록할 것.
 */
class InstanceLeaseLifecycle(
    private val context: ConfigurableApplicationContext,
) : InitializingBean, DisposableBean {

    private val log = LogFactory.getLog(InstanceLeaseLifecycle::class.java)
    private val environment: Environment = context.environment
    private val serviceId: Long = checkNotNull(IdentifierSettings.serviceId(environment))

    private var lease: InstanceLease? = null
    private var scheduler: ScheduledExecutorService? = null

    @Volatile
    private var refusedTraffic = false

    /** 임차로 얻은 인스턴스 번호. 저장소가 없어 0 으로 도는 중이거나 임차를 잃었으면 null. */
    val instanceId: Int? get() = lease?.instanceId

    /** 임차 모드에서 지금 id 를 발급할 수 있는가. */
    val available: Boolean get() = lease?.available ?: true

    override fun afterPropertiesSet() {
        val store = resolveStore()
        if (store == null) {
            check(!environment.getProperty(IdentifierSettings.LEASE_REQUIRED_PROPERTY, Boolean::class.java, false)) {
                "인스턴스 번호를 임차할 저장소가 없다(${IdentifierSettings.LEASE_REQUIRED_PROPERTY}=true). " +
                    "PostgreSQL DataSource · MongoTemplate · RedisConnectionFactory 중 하나를 두거나 " +
                    "InstanceLeaseStore 빈을 등록할 것. 단일 인스턴스로만 돌 거라면 " +
                    "${IdentifierSettings.INSTANCE_ID_PROPERTY} 를 직접 줄 것."
            }
            val nodeId = IdentifierSettings.nodeId(serviceId, 0)
            TsidGenerator.configure(nodeId)
            log.warn(
                "식별자 노드 번호 = $nodeId (service=$serviceId, instance=0). 인스턴스 번호를 임차할 저장소가 없어 " +
                    "단일 인스턴스로 본다 — 이 애플리케이션을 여러 개 띄우면 id 가 겹친다. " +
                    "(${IdentifierSettings.LEASE_REQUIRED_PROPERTY}=true 로 두면 이 상황에서 기동을 막는다)"
            )
            return
        }

        val options = options()
        val created = InstanceLease(serviceId.toInt(), store, options, listener = LoggingListener(store))
        created.acquire()
        lease = created
        LeasedNodeId.activate(created)

        scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "identifier-lease").apply { isDaemon = true }
        }.also {
            val interval = options.heartbeatInterval.toMillis()
            it.scheduleWithFixedDelay({ runCatching { created.heartbeat() } }, interval, interval, TimeUnit.MILLISECONDS)
        }
    }

    override fun destroy() {
        scheduler?.shutdownNow()
        lease?.let {
            it.release()
            LeasedNodeId.deactivate(it)
            log.info("인스턴스 번호 임차를 반납했다 (service=$serviceId).")
        }
    }

    private fun options(): InstanceLease.Options {
        val defaults = InstanceLease.Options()
        val ttl = IdentifierSettings.duration(environment, IdentifierSettings.LEASE_TTL_PROPERTY, defaults.ttl)
        val reuseDelay = IdentifierSettings.duration(environment, IdentifierSettings.LEASE_REUSE_DELAY_PROPERTY, defaults.reuseDelay)
        return InstanceLease.Options(
            ttl = ttl,
            // ttl 만 바꿔도 규칙(1/3 이하)에 걸리지 않게 기본값을 ttl 에서 끌어온다.
            heartbeatInterval = IdentifierSettings.duration(environment, IdentifierSettings.LEASE_HEARTBEAT_PROPERTY, ttl.dividedBy(6)),
            reuseDelay = reuseDelay,
            acquireTimeout = IdentifierSettings.duration(
                environment, IdentifierSettings.LEASE_ACQUIRE_TIMEOUT_PROPERTY, ttl.plus(reuseDelay).plusSeconds(5),
            ),
        )
    }

    // ---------- 저장소 선택 ----------

    private fun resolveStore(): InstanceLeaseStore? {
        val beans: ListableBeanFactory = context.beanFactory
        beans.getBeanProvider(InstanceLeaseStore::class.java).ifUnique?.let { return it }

        return when (val kind = environment.getProperty(IdentifierSettings.LEASE_STORE_PROPERTY, "auto").trim().lowercase()) {
            "auto" -> jdbc(beans, strict = false) ?: mongo(beans) ?: redis(beans)
            "jdbc" -> jdbc(beans, strict = true) ?: missing(kind, "PostgreSQL DataSource")
            "mongo" -> mongo(beans) ?: missing(kind, "ReactiveMongoTemplate / MongoTemplate")
            "redis" -> redis(beans) ?: missing(kind, "RedisConnectionFactory")
            else -> error("${IdentifierSettings.LEASE_STORE_PROPERTY} 는 auto · jdbc · mongo · redis 중 하나여야 한다: '$kind'")
        }
    }

    private fun missing(kind: String, bean: String): Nothing =
        error("${IdentifierSettings.LEASE_STORE_PROPERTY}=$kind 인데 $bean 빈이 없다(또는 여럿이라 고를 수 없다).")

    private fun jdbc(beans: ListableBeanFactory, strict: Boolean): InstanceLeaseStore? {
        val dataSource = beans.getBeanProvider(DataSource::class.java).ifUnique ?: return null
        if (!JdbcInstanceLeaseStore.supports(dataSource)) {
            check(!strict) { "${IdentifierSettings.LEASE_STORE_PROPERTY}=jdbc 는 PostgreSQL 만 지원한다." }
            log.info("DataSource 가 PostgreSQL 이 아니라 인스턴스 번호 임차 저장소로 쓰지 않는다.")
            return null
        }
        val table = environment.getProperty(IdentifierSettings.LEASE_TABLE_PROPERTY, JdbcInstanceLeaseStore.DEFAULT_TABLE)
        return JdbcInstanceLeaseStore(dataSource, table).also {
            if (environment.getProperty(IdentifierSettings.LEASE_INITIALIZE_SCHEMA_PROPERTY, Boolean::class.java, true)) {
                it.initializeSchema()
            }
        }
    }

    private fun mongo(beans: ListableBeanFactory): InstanceLeaseStore? {
        if (!present("org.springframework.data.mongodb.core.MongoTemplate")) return null
        val collection = environment.getProperty(IdentifierSettings.LEASE_COLLECTION_PROPERTY, MongoInstanceLeaseStore.DEFAULT_COLLECTION)
        return MongoStores.reactive(beans, collection) ?: MongoStores.blocking(beans, collection)
    }

    private fun redis(beans: ListableBeanFactory): InstanceLeaseStore? {
        if (!present("org.springframework.data.redis.connection.RedisConnectionFactory")) return null
        val prefix = environment.getProperty(IdentifierSettings.LEASE_KEY_PREFIX_PROPERTY, RedisInstanceLeaseStore.DEFAULT_KEY_PREFIX)
        return RedisStores.of(beans, prefix)
    }

    private fun present(className: String) = ClassUtils.isPresent(className, context.classLoader)

    /** 선택 라이브러리의 타입은 이 객체들 안에서만 만진다 — 클래스가 없는 애플리케이션에서 로딩되지 않게. */
    private object MongoStores {
        fun reactive(beans: ListableBeanFactory, collection: String): InstanceLeaseStore? {
            if (!ClassUtils.isPresent("com.mongodb.reactivestreams.client.MongoClient", null)) return null
            val template = beans.getBeanProvider(org.springframework.data.mongodb.core.ReactiveMongoTemplate::class.java).ifUnique
            return template?.let { MongoInstanceLeaseStore.of(it, collection) }
        }

        fun blocking(beans: ListableBeanFactory, collection: String): InstanceLeaseStore? {
            if (!ClassUtils.isPresent("com.mongodb.client.MongoClient", null)) return null
            val template = beans.getBeanProvider(org.springframework.data.mongodb.core.MongoTemplate::class.java).ifUnique
            return template?.let { MongoInstanceLeaseStore.of(it, collection) }
        }
    }

    private object RedisStores {
        fun of(beans: ListableBeanFactory, prefix: String): InstanceLeaseStore? {
            val factory = beans.getBeanProvider(org.springframework.data.redis.connection.RedisConnectionFactory::class.java).ifUnique
            return factory?.let { RedisInstanceLeaseStore(it, prefix) }
        }
    }

    // ---------- 관측 ----------

    private inner class LoggingListener(private val store: InstanceLeaseStore) : InstanceLease.Listener {

        override fun onAcquired(instanceId: Int, nodeId: Long, reacquired: Boolean) {
            log.info(
                "식별자 노드 번호 = $nodeId (service=$serviceId, instance=$instanceId" +
                    (if (reacquired) ", 재임차" else "") + "). 인스턴스 번호를 ${store.description} 에서 임차했다."
            )
        }

        override fun onLost(instanceId: Int, reason: String) {
            log.error(reason)
        }

        override fun onRenewalFailed(instanceId: Int, error: Exception, remainingMillis: Long) {
            log.warn(
                "인스턴스 번호 $instanceId 의 임차 갱신에 실패했다(${store.description}). " +
                    (if (remainingMillis > 0) "남은 유효 시간 ${remainingMillis}ms — 그 안에 갱신되지 않으면 id 발급을 멈춘다."
                    else "유효 시간이 지나 id 발급을 멈춘 상태다."),
                error,
            )
        }

        override fun onReacquireFailed(error: Exception?) {
            if (error == null) log.error("인스턴스 번호를 다시 임차하지 못했다 — 빈 번호가 없다(service=$serviceId). 계속 시도한다.")
            else log.error("인스턴스 번호를 다시 임차하지 못했다(service=$serviceId). 계속 시도한다.", error)
        }

        /**
         * id 를 못 만드는 동안은 요청을 받아 봐야 실패하므로 준비 상태를 내린다(k8s 가 트래픽을 뺀다).
         * 우리가 내린 경우에만 다시 올린다 — 종료 등 다른 이유로 내려간 상태를 덮어쓰지 않기 위해서다.
         */
        override fun onAvailabilityChanged(available: Boolean, reason: String?) {
            if (!available) {
                log.error("id 발급을 멈춘다: $reason")
                refusedTraffic = true
                runCatching { AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC) }
            } else {
                log.info("id 발급을 재개한다 (service=$serviceId, instance=${lease?.instanceId}).")
                if (refusedTraffic && context.isRunning) {
                    refusedTraffic = false
                    runCatching { AvailabilityChangeEvent.publish(context, ReadinessState.ACCEPTING_TRAFFIC) }
                }
            }
        }
    }
}
