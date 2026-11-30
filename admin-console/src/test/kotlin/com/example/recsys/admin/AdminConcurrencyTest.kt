package com.example.recsys.admin

import com.example.recsys.admin.common.BadRequestException
import com.example.recsys.admin.common.ConflictException
import com.example.recsys.admin.common.PageRequestParams
import com.example.recsys.admin.experiment.ExperimentRequest
import com.example.recsys.admin.experiment.ExperimentService
import com.example.recsys.admin.experiment.ExperimentStatus
import com.example.recsys.admin.experiment.GroupRequest
import com.example.recsys.admin.model.ModelVersionService
import jakarta.persistence.EntityManagerFactory
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.hibernate.SessionFactory
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.init.ScriptUtils
import org.springframework.test.annotation.DirtiesContext
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import javax.sql.DataSource

/** 4단계 리뷰 #5, #12 회귀: 동시 실행 경합, N+1, 시드 재실행, 실험 이름 변경 */
@SpringBootTest(
    properties = [
        "spring.datasource.url=jdbc:h2:mem:adminconc;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        "spring.sql.init.data-locations=classpath:db/admin-seed.sql,classpath:test-data.sql",
        "spring.jpa.properties.hibernate.generate_statistics=true",
    ],
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class AdminConcurrencyTest {

    @Autowired lateinit var experiments: ExperimentService
    @Autowired lateinit var models: ModelVersionService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var dataSource: DataSource
    @Autowired lateinit var emf: EntityManagerFactory

    private fun draft(name: String) = experiments.create(
        ExperimentRequest(name, groups = listOf(GroupRequest("a", "popularity", 50), GroupRequest("b", "item_cf", 50))), "t")

    /** 두 요청이 동시에 "RUNNING 없음" 을 보고 둘 다 시작하던 경합 → 잠금 행으로 정확히 하나만 */
    private fun <T> race(vararg tasks: () -> T): List<Result<T>> {
        val pool = Executors.newFixedThreadPool(tasks.size)
        val gate = CountDownLatch(1)
        try {
            val futures = tasks.map { t -> pool.submit(Callable { gate.await(); runCatching { t() } }) }
            gate.countDown()
            return futures.map { it.get() }
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun `동시에 두 실험을 시작해도 RUNNING 은 하나`() {
        val seed = experiments.list(PageRequestParams.of(0, 10)).content.first { it.name == "rec-algo-v1" }
        experiments.stop(seed.experimentId, seed.version, "t")
        val a = draft("exp-a")
        val b = draft("exp-b")
        repeat(1) {
            val results = race({ experiments.start(a.experimentId, a.version, "u1") }, { experiments.start(b.experimentId, b.version, "u2") })
            assertThat(results.count { it.isSuccess }).isEqualTo(1)
            assertThat(results.mapNotNull { it.exceptionOrNull() }.single()).isInstanceOf(ConflictException::class.java)
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM experiment WHERE status = 'RUNNING'", Long::class.java)).isEqualTo(1)
    }

    /** previous 를 잠금 안에서 읽으므로 동시 롤백 두 번 = 순서대로 v2→v1→v2 (예전엔 한쪽이 같은 previous 를 보고 ALREADY_ACTIVE) */
    @Test
    fun `동시 롤백 두 번은 순서대로 적용된다`() {
        val results = race({ models.rollback("u1") }, { models.rollback("u2") })
        assertThat(results).allMatch { it.isSuccess }
        val pointer = jdbc.queryForMap("SELECT version, previous_version FROM active_model_version WHERE id = 1")
        assertThat(pointer["version"]).isEqualTo("v2")
        assertThat(pointer["previous_version"]).isEqualTo("v1")
    }

    @Test
    fun `실험 목록은 groups 를 배치 로딩한다 (N+1 없음)`() {
        repeat(5) { draft("exp-list-$it") }
        val stats = emf.unwrap(SessionFactory::class.java).statistics
        stats.clear()
        val page = experiments.list(PageRequestParams.of(0, 20))
        assertThat(page.content).hasSize(6)
        // 목록 1 + count 1 + groups 배치 1. N+1 이면 6개 이상 더 나간다
        assertThat(stats.prepareStatementCount).isLessThanOrEqualTo(3)
    }

    @Test
    fun `시드를 다시 실행해도 운영자가 바꾼 그룹에 treatment 가 또 붙지 않는다`() {
        val seedId = jdbc.queryForObject("SELECT experiment_id FROM experiment WHERE name = 'rec-algo-v1'", Long::class.java)
        jdbc.update("DELETE FROM experiment_group WHERE experiment_id = ?", seedId)
        jdbc.update("INSERT INTO experiment_group (experiment_id, group_name, algorithm, traffic_percent, sort_order) VALUES (?, 'a', 'popularity', 30, 0), (?, 'b', 'bpr_mf', 70, 1)", seedId, seedId)
        dataSource.connection.use { ScriptUtils.executeSqlScript(it, ClassPathResource("db/admin-seed.sql")) }
        dataSource.connection.use { ScriptUtils.executeSqlScript(it, ClassPathResource("db/admin-seed.sql")) }
        assertThat(jdbc.queryForObject("SELECT SUM(traffic_percent) FROM experiment_group WHERE experiment_id = ?", Long::class.java, seedId)).isEqualTo(100)
        assertThat(jdbc.queryForList("SELECT group_name FROM experiment_group WHERE experiment_id = ? ORDER BY sort_order", String::class.java, seedId))
            .containsExactly("a", "b")
    }

    @Test
    fun `DRAFT 실험의 이름 변경은 조용히 무시하지 않고 400`() {
        val e = draft("exp-name")
        assertThatThrownBy {
            experiments.update(e.experimentId, ExperimentRequest("exp-renamed", groups = listOf(GroupRequest("a", "popularity", 50), GroupRequest("b", "item_cf", 50)), version = e.version), "t")
        }.isInstanceOf(BadRequestException::class.java).hasMessageContaining("이름")
        assertThat(experiments.get(e.experimentId).status).isEqualTo(ExperimentStatus.DRAFT)
    }
}
