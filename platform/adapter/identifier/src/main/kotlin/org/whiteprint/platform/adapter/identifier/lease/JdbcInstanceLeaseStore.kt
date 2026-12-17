package org.whiteprint.platform.adapter.identifier.lease

import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import javax.sql.DataSource

/**
 * PostgreSQL 임차 저장소. 서비스가 이미 쓰는 자기 DB 에 표 하나를 둔다(`jdbc/identifierInstanceLease.sql`).
 *
 * - 획득은 `INSERT ... ON CONFLICT DO UPDATE ... WHERE 만료 + reuseDelay <= now` **한 문장**이라 원자적이다.
 * - 시각은 전부 DB 의 `clock_timestamp()` 다 — 파드 시계는 비교에 들어가지 않는다.
 * - 순수 JDBC 다(스프링 트랜잭션·JPA 와 무관). 커넥션을 잠깐 빌려 autocommit 으로 한 문장만 실행하고 돌려준다 —
 *   풀의 기본이 `auto-commit: false` 여도 임차 갱신이 커밋되지 않은 채 남지 않게 하기 위해서다.
 *
 * ⚠ `ON CONFLICT` 는 PostgreSQL 문법이다. 다른 DB 는 [InstanceLeaseStore] 를 직접 구현해 빈으로 등록할 것.
 */
class JdbcInstanceLeaseStore(
    private val dataSource: DataSource,
    private val table: String = DEFAULT_TABLE,
) : InstanceLeaseStore {

    init {
        // 표 이름은 SQL 에 그대로 들어간다 — 설정값이라도 식별자 문자만 허용한다.
        require(TABLE_NAME.matches(table)) { "임차 표 이름이 올바르지 않다: '$table'" }
    }

    override val description: String = "postgresql:$table"

    private val acquireSql = """
        INSERT INTO $table AS l (service_id, instance_id, owner, holder, acquired_at, renewed_at, expires_at)
        VALUES (?, ?, ?, ?, clock_timestamp(), clock_timestamp(), clock_timestamp() + (? * interval '1 millisecond'))
        ON CONFLICT (service_id, instance_id) DO UPDATE
        SET owner = EXCLUDED.owner,
            holder = EXCLUDED.holder,
            acquired_at = EXCLUDED.acquired_at,
            renewed_at = EXCLUDED.renewed_at,
            expires_at = EXCLUDED.expires_at
        WHERE l.expires_at + (? * interval '1 millisecond') <= clock_timestamp()
    """.trimIndent()

    private val renewSql = """
        UPDATE $table
        SET renewed_at = clock_timestamp(),
            expires_at = clock_timestamp() + (? * interval '1 millisecond')
        WHERE service_id = ? AND instance_id = ? AND owner = ?
    """.trimIndent()

    private val releaseSql = """
        UPDATE $table
        SET expires_at = LEAST(expires_at, clock_timestamp())
        WHERE service_id = ? AND instance_id = ? AND owner = ?
    """.trimIndent()

    private val snapshotSql = """
        SELECT instance_id, holder,
               CAST(EXTRACT(EPOCH FROM (expires_at - clock_timestamp())) * 1000 AS bigint) AS remaining_millis
        FROM $table
        WHERE service_id = ?
    """.trimIndent()

    /**
     * 표가 없으면 만든다. 여러 인스턴스가 동시에 떠서 `CREATE TABLE IF NOT EXISTS` 끼리 부딪히거나
     * 계정에 DDL 권한이 없어 실패해도, **표가 이미 있으면** 통과한다. 없으면 SQL 위치를 알려 주며 실패한다.
     */
    fun initializeSchema() {
        val created = runCatching {
            autoCommit { connection -> connection.createStatement().use { it.execute(createTableSql(table)) } }
        }
        runCatching {
            autoCommit { connection -> connection.createStatement().use { it.execute("SELECT 1 FROM $table WHERE 1 = 0") } }
        }.onFailure { missing ->
            created.exceptionOrNull()?.let(missing::addSuppressed)
            throw IllegalStateException(
                "인스턴스 번호 임차 표 '$table' 이 없고 만들지도 못했다. " +
                    "adapter-identifier 의 jdbc/identifierInstanceLease.sql 을 이 DB 에 적용할 것.",
                missing,
            )
        }
    }

    override fun tryAcquire(serviceId: Int, slot: Int, owner: String, holder: String, ttl: Duration, reuseDelay: Duration): Boolean =
        autoCommit { connection ->
            connection.prepareStatement(acquireSql).use { statement ->
                statement.setInt(1, serviceId)
                statement.setInt(2, slot)
                statement.setString(3, owner)
                statement.setString(4, holder.take(HOLDER_LENGTH))
                statement.setLong(5, ttl.toMillis())
                statement.setLong(6, reuseDelay.toMillis())
                statement.executeUpdate() == 1
            }
        }

    override fun renew(serviceId: Int, slot: Int, owner: String, ttl: Duration, reuseDelay: Duration): Boolean =
        autoCommit { connection ->
            connection.prepareStatement(renewSql).use { statement ->
                statement.setLong(1, ttl.toMillis())
                statement.setInt(2, serviceId)
                statement.setInt(3, slot)
                statement.setString(4, owner)
                statement.executeUpdate() == 1
            }
        }

    override fun release(serviceId: Int, slot: Int, owner: String, reuseDelay: Duration) {
        autoCommit { connection ->
            connection.prepareStatement(releaseSql).use { statement ->
                statement.setInt(1, serviceId)
                statement.setInt(2, slot)
                statement.setString(3, owner)
                statement.executeUpdate()
            }
        }
    }

    override fun snapshot(serviceId: Int, reuseDelay: Duration): List<InstanceLeaseStore.SlotState> =
        autoCommit { connection ->
            connection.prepareStatement(snapshotSql).use { statement ->
                statement.setInt(1, serviceId)
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(InstanceLeaseStore.SlotState(rows.getInt(1), rows.getString(2) ?: "", rows.getLong(3)))
                        }
                    }
                }
            }
        }

    private fun <T> autoCommit(block: (Connection) -> T): T =
        dataSource.connection.use { connection ->
            val previous = connection.autoCommit
            if (!previous) connection.autoCommit = true
            try {
                block(connection)
            } finally {
                if (!previous) {
                    try {
                        connection.autoCommit = false
                    } catch (_: SQLException) {
                        // 커넥션이 이미 깨졌다 — 풀이 버린다.
                    }
                }
            }
        }

    companion object {
        const val DEFAULT_TABLE = "identifier_instance_lease"
        private const val HOLDER_LENGTH = 255
        private val TABLE_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?")

        /** `jdbc/identifierInstanceLease.sql` 과 같은 정의여야 한다. */
        fun createTableSql(table: String): String = """
            CREATE TABLE IF NOT EXISTS $table (
                service_id  INTEGER      NOT NULL,
                instance_id INTEGER      NOT NULL,
                owner       VARCHAR(64)  NOT NULL,
                holder      VARCHAR(255) NOT NULL,
                acquired_at TIMESTAMPTZ  NOT NULL,
                renewed_at  TIMESTAMPTZ  NOT NULL,
                expires_at  TIMESTAMPTZ  NOT NULL,
                PRIMARY KEY (service_id, instance_id)
            )
        """.trimIndent()

        /** 이 저장소가 쓸 수 있는 DB 인가(PostgreSQL). 접속 오류는 그대로 던진다. */
        fun supports(dataSource: DataSource): Boolean =
            dataSource.connection.use { it.metaData.databaseProductName.equals("PostgreSQL", ignoreCase = true) }
    }
}
