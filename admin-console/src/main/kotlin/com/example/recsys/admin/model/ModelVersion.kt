package com.example.recsys.admin.model

import com.example.recsys.admin.audit.AuditService
import com.example.recsys.admin.common.ConflictException
import com.example.recsys.admin.common.NotFoundException
import com.example.recsys.admin.common.PageRequestParams
import com.example.recsys.admin.common.PageResponse
import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.ibatis.annotations.Mapper
import org.apache.ibatis.annotations.Param
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDateTime

data class ModelVersionRow(
    var version: String = "",
    var status: String = "",
    var createdAt: LocalDateTime? = null,
    var activatedAt: LocalDateTime? = null,
    var metricsJson: String? = null,
    var note: String? = null,
    var candidateRows: Long = 0,
)

data class ActivePointerRow(var version: String = "", var previousVersion: String? = null, var switchedAt: LocalDateTime? = null)

/**
 * 모델 버전 테이블은 pipeline 이 소유한다 (스키마도 pipeline 쪽 db/serving-schema.sql).
 * 남의 테이블에 엔티티를 만들면 소유권이 흐려지고 스키마 변경 때 같이 깨지므로, 필요한 SQL 만 MyBatis 로 쓴다.
 */
@Mapper
interface ModelVersionMapper {
    fun list(@Param("limit") limit: Int, @Param("offset") offset: Long): List<ModelVersionRow>
    fun count(): Long
    fun find(@Param("version") version: String): ModelVersionRow?
    fun pointerForUpdate(): ActivePointerRow?
    fun pointer(): ActivePointerRow?
    fun popularRows(@Param("version") version: String): Long
    fun updatePointer(@Param("version") version: String, @Param("previous") previous: String?): Int
    fun updateStatus(@Param("version") version: String, @Param("status") status: String, @Param("note") note: String?): Int
}

data class ModelVersionResponse(
    val version: String, val status: String, val createdAt: LocalDateTime?, val activatedAt: LocalDateTime?,
    val metrics: Any?, val note: String?, val candidateRows: Long, val active: Boolean,
)

@Service
class ModelVersionService(
    private val mapper: ModelVersionMapper,
    private val audit: AuditService,
    private val objectMapper: ObjectMapper,
) {
    @Transactional(readOnly = true)
    fun list(page: PageRequestParams): Map<String, Any?> {
        val active = mapper.pointer()
        val rows = mapper.list(page.size, page.offset).map { toResponse(it, active?.version) }
        return mapOf("pointer" to active, "versions" to PageResponse(rows, page.page, page.size, mapper.count()))
    }

    @Transactional(readOnly = true)
    fun get(version: String) = toResponse(mapper.find(version) ?: throw NotFoundException("모델 버전", version), mapper.pointer()?.version)

    /**
     * 활성 버전 전환. pipeline 의 ServingModelRegistry.activate 와 같은 규칙:
     * 포인터 행을 잠그고(FOR UPDATE) 한 트랜잭션에서 포인터와 상태를 같이 바꾼다.
     * 추천 데이터가 지워진(PURGED) 버전이나 검증 실패(FAILED) 버전으로는 바꿀 수 없다.
     */
    @Transactional
    fun activate(version: String, actor: String, reason: String = "admin-console"): ActivePointerRow {
        // 포인터 잠금을 "먼저" 잡는다 (4단계 리뷰 #5). 예전엔 대상 상태·데이터를 확인한 뒤에 잠가서,
        // 그 사이 pipeline publish/cleanup 이 대상을 PURGED 로 바꿔도 전환이 진행될 수 있었다.
        val current = mapper.pointerForUpdate() ?: throw ConflictException("NO_POINTER", "활성 포인터가 없습니다 (pipeline publish 를 먼저 실행)")
        return switchLocked(current, version, actor, reason)
    }

    /**
     * 직전 버전으로 되돌린다. previous 를 잠금 안에서 읽는다 (4단계 리뷰 #5, 1단계 #7 의 admin-console 쪽).
     * 예전엔 잠금 없이 previous 를 읽어서, 두 운영자가 동시에 롤백하면 둘 다 같은 "이전 버전" 을 보고 한쪽이 ALREADY_ACTIVE 로 실패했다.
     */
    @Transactional
    fun rollback(actor: String): ActivePointerRow {
        val current = mapper.pointerForUpdate() ?: throw ConflictException("NO_POINTER", "활성 포인터가 없습니다")
        val prev = current.previousVersion ?: throw ConflictException("NO_PREVIOUS", "되돌릴 이전 버전이 없습니다")
        return switchLocked(current, prev, actor, "rollback")
    }

    /** 호출 전에 pointerForUpdate() 로 잠금을 잡고 있어야 한다 */
    private fun switchLocked(current: ActivePointerRow, version: String, actor: String, reason: String): ActivePointerRow {
        if (current.version == version) throw ConflictException("ALREADY_ACTIVE", "이미 활성 버전입니다: $version")
        val target = mapper.find(version) ?: throw NotFoundException("모델 버전", version)
        if (target.status !in setOf("RETIRED", "ACTIVE")) throw ConflictException("NOT_ACTIVATABLE", "${target.status} 버전은 활성화할 수 없습니다")
        if (mapper.popularRows(version) == 0L) throw ConflictException("NO_DATA", "버전 $version 의 추천 데이터가 없습니다")
        mapper.updatePointer(version, current.version)
        mapper.updateStatus(current.version, "RETIRED", null)
        mapper.updateStatus(version, "ACTIVE", "$reason by $actor")
        audit.record(actor, "ACTIVATE", "MODEL_VERSION", version, mapOf("from" to current.version, "to" to version))
        return mapper.pointer()!!
    }

    private fun toResponse(r: ModelVersionRow, active: String?) = ModelVersionResponse(
        r.version, r.status, r.createdAt, r.activatedAt,
        r.metricsJson?.let { runCatching { objectMapper.readTree(it) }.getOrNull() }, r.note, r.candidateRows, r.version == active,
    )
}

@RestController
@RequestMapping("/api/models")
class ModelVersionController(private val service: ModelVersionService) {
    @GetMapping
    fun list(@RequestParam(required = false) page: Int?, @RequestParam(required = false) size: Int?) =
        service.list(PageRequestParams.of(page, size))

    @GetMapping("/{version}") fun get(@PathVariable version: String) = service.get(version)

    @PostMapping("/{version}/activate")
    fun activate(@RequestHeader("X-Admin-User") actor: String, @PathVariable version: String) = service.activate(version, actor)

    @PostMapping("/rollback")
    fun rollback(@RequestHeader("X-Admin-User") actor: String) = service.rollback(actor)
}
