package com.example.recsys.admin.experiment

import com.example.recsys.admin.audit.AuditService
import com.example.recsys.admin.common.ApiException
import com.example.recsys.admin.common.BadRequestException
import com.example.recsys.admin.common.ConflictException
import com.example.recsys.admin.common.NotFoundException
import com.example.recsys.admin.common.PageRequestParams
import com.example.recsys.admin.common.PageResponse
import com.example.recsys.admin.common.checkVersion
import com.example.recsys.admin.slot.Catalog
import jakarta.persistence.CascadeType
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.OneToMany
import jakarta.persistence.OrderBy
import jakarta.persistence.Table
import jakarta.persistence.Version
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDateTime

enum class ExperimentStatus { DRAFT, RUNNING, STOPPED }

@Entity
@Table(name = "experiment")
class ExperimentEntity(
    @Column(unique = true) var name: String = "",
    var salt: String = "",
    @Column(name = "status") var statusText: String = ExperimentStatus.DRAFT.name,
    var description: String? = null,
    @Column(name = "started_at") var startedAt: LocalDateTime? = null,
    @Column(name = "ended_at") var endedAt: LocalDateTime? = null,
    @Column(name = "created_at") var createdAt: LocalDateTime = LocalDateTime.now(),
    @Column(name = "updated_at") var updatedAt: LocalDateTime = LocalDateTime.now(),
    @Column(name = "updated_by") var updatedBy: String = "",
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "experiment_id")
    var experimentId: Long? = null

    @Version
    var version: Long = 0

    /**
     * @BatchSize: 실험 목록(페이지)에서 groups 를 하나씩 지연 로딩하면 실험 수만큼 SELECT 가 더 나간다(N+1, 4단계 리뷰 #12).
     * 목록 조회에 fetch join 을 쓰면 컬렉션 + 페이지네이션이라 Hibernate 가 메모리에서 페이징한다(HHH90003004 경고).
     * 그래서 "부모 N개의 groups 를 IN 절 한 번에" 읽는 배치 로딩을 쓴다 → 1 + 1 쿼리.
     */
    @OneToMany(mappedBy = "experiment", cascade = [CascadeType.ALL], orphanRemoval = true)
    @OrderBy("sortOrder ASC")
    @org.hibernate.annotations.BatchSize(size = 100)
    var groups: MutableList<ExperimentGroupEntity> = mutableListOf()

    var status: ExperimentStatus
        get() = ExperimentStatus.valueOf(statusText)
        set(v) { statusText = v.name }
}

@Entity
@Table(name = "experiment_group")
class ExperimentGroupEntity(
    @Column(name = "group_name") var groupName: String = "",
    var algorithm: String = "",
    @Column(name = "traffic_percent") var trafficPercent: Int = 0,
    @Column(name = "sort_order") var sortOrder: Int = 0,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "experiment_id", nullable = false)
    var experiment: ExperimentEntity? = null
}

interface ExperimentRepository : JpaRepository<ExperimentEntity, Long> {
    fun findByStatusText(status: String): List<ExperimentEntity>
}

/**
 * "RUNNING 은 하나만" 을 지키는 잠금 행 (4단계 리뷰 #5).
 * RUNNING 을 조회한 뒤 바꾸는 방식은 두 요청이 동시에 "RUNNING 없음" 을 보고 둘 다 시작할 수 있다(check-then-act 경합).
 * MySQL 은 부분 유니크 인덱스(WHERE status='RUNNING')가 없어서, 고정된 잠금 행을 FOR UPDATE 로 잡아 start 를 한 줄로 세운다.
 */
@org.apache.ibatis.annotations.Mapper
interface AdminLockMapper {
    @org.apache.ibatis.annotations.Select("SELECT lock_name FROM admin_lock WHERE lock_name = #{name} FOR UPDATE")
    fun lock(@org.apache.ibatis.annotations.Param("name") name: String): String?
}

data class GroupRequest(
    @field:Pattern(regexp = "[a-z0-9_]{1,32}") val name: String,
    @field:NotBlank val algorithm: String,
    @field:Min(1) @field:Max(100) val trafficPercent: Int,
)

data class ExperimentRequest(
    @field:Pattern(regexp = "[a-z0-9-]{3,64}", message = "소문자/숫자/- 3~64자") val name: String,
    @field:Size(max = 500) val description: String? = null,
    @field:Valid @field:Size(min = 2, max = 5) val groups: List<GroupRequest>,
    val version: Long? = null,
)

data class GroupResponse(val name: String, val algorithm: String, val trafficPercent: Int, val bucketFrom: Int, val bucketTo: Int)

data class ExperimentResponse(
    val experimentId: Long, val name: String, val salt: String, val status: ExperimentStatus, val description: String?,
    val groups: List<GroupResponse>, val startedAt: LocalDateTime?, val endedAt: LocalDateTime?, val version: Long,
    val updatedAt: LocalDateTime, val updatedBy: String,
) {
    companion object {
        fun of(e: ExperimentEntity) = ExperimentResponse(
            e.experimentId!!, e.name, e.salt, e.status, e.description, ExperimentRules.toBuckets(e.groups),
            e.startedAt, e.endedAt, e.version, e.updatedAt, e.updatedBy,
        )
    }
}

/** 실험 규칙 (순수 함수, 단위 테스트 대상) */
object ExperimentRules {
    fun validate(req: ExperimentRequest): List<String> {
        val errors = mutableListOf<String>()
        val sum = req.groups.sumOf { it.trafficPercent }
        if (sum != 100) errors += "트래픽 비율 합은 100 이어야 합니다 (현재 $sum)"
        req.groups.filter { it.algorithm !in Catalog.ALGORITHMS }.forEach { errors += "그룹 ${it.name}: 알 수 없는 알고리즘 ${it.algorithm}" }
        req.groups.groupBy { it.name }.filter { it.value.size > 1 }.keys.forEach { errors += "그룹 이름 중복: $it" }
        return errors
    }

    /** 비율(%) → recommend-api 가 쓰는 버킷 구간 [from, to]. 정렬 순서대로 0부터 채운다. */
    fun toBuckets(groups: List<ExperimentGroupEntity>): List<GroupResponse> {
        var start = 0
        return groups.sortedBy { it.sortOrder }.map { g ->
            GroupResponse(g.groupName, g.algorithm, g.trafficPercent, start, start + g.trafficPercent - 1).also { start += g.trafficPercent }
        }
    }

    /**
     * 상태 전이: DRAFT → RUNNING → STOPPED (되돌릴 수 없음).
     * 왜 RUNNING 중 수정을 막나? 비율을 바꾸면 버킷 경계가 움직여 이미 배정된 유저가 다른 그룹으로 넘어간다 → 실험 결과 오염.
     * 바꾸고 싶으면 새 실험(새 salt)을 만들어야 한다.
     */
    fun requireTransition(from: ExperimentStatus, to: ExperimentStatus) {
        val ok = (from == ExperimentStatus.DRAFT && to == ExperimentStatus.RUNNING) ||
            (from == ExperimentStatus.RUNNING && to == ExperimentStatus.STOPPED)
        if (!ok) throw ConflictException("INVALID_STATE", "실험 상태를 $from → $to 로 바꿀 수 없습니다")
    }
}

@Service
class ExperimentService(
    private val repository: ExperimentRepository,
    private val audit: AuditService,
    private val locks: AdminLockMapper,
) {

    @Transactional(readOnly = true)
    fun list(page: PageRequestParams): PageResponse<ExperimentResponse> = PageResponse.of(
        repository.findAll(PageRequest.of(page.page, page.size, Sort.by(Sort.Direction.DESC, "experimentId"))),
        ExperimentResponse::of,
    )

    @Transactional(readOnly = true)
    fun get(id: Long) = ExperimentResponse.of(find(id))

    @Transactional
    fun create(req: ExperimentRequest, actor: String): ExperimentResponse {
        validate(req)
        // salt = 실험 이름. 실험마다 달라야 유저가 실험 간에 독립적으로 섞인다.
        val e = ExperimentEntity(name = req.name, salt = req.name, description = req.description, updatedBy = actor)
        replaceGroups(e, req)
        val saved = repository.saveAndFlush(e)
        audit.record(actor, "CREATE", "EXPERIMENT", saved.experimentId!!, req)
        return ExperimentResponse.of(saved)
    }

    @Transactional
    fun update(id: Long, req: ExperimentRequest, actor: String): ExperimentResponse {
        val e = find(id)
        checkVersion("실험 $id", e.version, req.version ?: throw BadRequestException("INVALID_ARGUMENT", "수정 시 version 은 필수입니다"))
        if (e.status != ExperimentStatus.DRAFT) throw ConflictException("INVALID_STATE", "DRAFT 상태에서만 수정할 수 있습니다 (현재 ${e.status})")
        // 이름은 salt 와 같다(버킷 배정의 기준). 바꾸려면 새 실험을 만든다. 예전엔 조용히 무시했다 (4단계 리뷰 #12)
        if (req.name != e.name) throw BadRequestException("NAME_IMMUTABLE", "실험 이름은 바꿀 수 없습니다 (${e.name} → ${req.name}). 새 실험을 만드세요")
        validate(req)
        e.description = req.description
        replaceGroups(e, req)
        touch(e, actor)
        repository.saveAndFlush(e)
        audit.record(actor, "UPDATE", "EXPERIMENT", id, req)
        return ExperimentResponse.of(e)
    }

    /** 시작: 동시에 RUNNING 은 하나만 (recommend-api 가 하나의 실험으로 버킷팅하는 구조) */
    @Transactional
    fun start(id: Long, version: Long, actor: String): ExperimentResponse {
        locks.lock("experiment_running") ?: throw IllegalStateException("admin_lock 행이 없습니다 (db/admin-seed.sql)")
        val e = find(id)
        checkVersion("실험 $id", e.version, version)
        ExperimentRules.requireTransition(e.status, ExperimentStatus.RUNNING)
        val running = repository.findByStatusText(ExperimentStatus.RUNNING.name)
        if (running.isNotEmpty()) throw ConflictException("ALREADY_RUNNING", "이미 진행 중인 실험이 있습니다: ${running.first().name}. 먼저 종료하세요")
        e.status = ExperimentStatus.RUNNING
        e.startedAt = LocalDateTime.now()
        touch(e, actor)
        repository.saveAndFlush(e)
        audit.record(actor, "START", "EXPERIMENT", id)
        return ExperimentResponse.of(e)
    }

    @Transactional
    fun stop(id: Long, version: Long, actor: String): ExperimentResponse {
        val e = find(id)
        checkVersion("실험 $id", e.version, version)
        ExperimentRules.requireTransition(e.status, ExperimentStatus.STOPPED)
        e.status = ExperimentStatus.STOPPED
        e.endedAt = LocalDateTime.now()
        touch(e, actor)
        repository.saveAndFlush(e)
        audit.record(actor, "STOP", "EXPERIMENT", id)
        return ExperimentResponse.of(e)
    }

    @Transactional(readOnly = true)
    fun running(): ExperimentEntity? = repository.findByStatusText(ExperimentStatus.RUNNING.name).firstOrNull()?.also { it.groups.size }

    private fun find(id: Long) = repository.findById(id).orElseThrow { NotFoundException("실험", id) }

    private fun validate(req: ExperimentRequest) {
        val errors = ExperimentRules.validate(req)
        if (errors.isNotEmpty()) throw ApiException(HttpStatus.BAD_REQUEST, "INVALID_EXPERIMENT", errors.joinToString(" / "))
    }

    private fun replaceGroups(e: ExperimentEntity, req: ExperimentRequest) {
        e.groups.clear()
        req.groups.forEachIndexed { i, g ->
            e.groups.add(ExperimentGroupEntity(g.name, g.algorithm, g.trafficPercent, i).also { it.experiment = e })
        }
    }

    private fun touch(e: ExperimentEntity, actor: String) {
        e.updatedAt = LocalDateTime.now()
        e.updatedBy = actor
    }
}

@RestController
@RequestMapping("/api/experiments")
class ExperimentController(private val service: ExperimentService) {
    @GetMapping
    fun list(@RequestParam(required = false) page: Int?, @RequestParam(required = false) size: Int?) =
        service.list(PageRequestParams.of(page, size))

    @GetMapping("/{id}") fun get(@PathVariable id: Long) = service.get(id)

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@RequestHeader("X-Admin-User") actor: String, @Valid @RequestBody req: ExperimentRequest) = service.create(req, actor)

    @PutMapping("/{id}")
    fun update(@RequestHeader("X-Admin-User") actor: String, @PathVariable id: Long, @Valid @RequestBody req: ExperimentRequest) =
        service.update(id, req, actor)

    @PostMapping("/{id}/start")
    fun start(@RequestHeader("X-Admin-User") actor: String, @PathVariable id: Long, @RequestParam version: Long) =
        service.start(id, version, actor)

    @PostMapping("/{id}/stop")
    fun stop(@RequestHeader("X-Admin-User") actor: String, @PathVariable id: Long, @RequestParam version: Long) =
        service.stop(id, version, actor)
}
