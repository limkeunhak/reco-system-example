package com.example.recsys.admin.audit

import com.example.recsys.admin.common.PageRequestParams
import com.example.recsys.admin.common.PageResponse
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.apache.ibatis.annotations.Mapper
import org.apache.ibatis.annotations.Param
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDateTime

/** 감사 로그 한 행. 쓰기(INSERT)는 JPA, 검색은 MyBatis(동적 조건). */
@Entity
@Table(name = "audit_log")
class AuditLogEntity(
    @Column(nullable = false) var actor: String = "",
    @Column(nullable = false) var action: String = "",
    @Column(name = "entity_type", nullable = false) var entityType: String = "",
    @Column(name = "entity_id", nullable = false) var entityId: String = "",
    @Column(length = 4000) var detail: String? = null,
    @Column(name = "created_at", nullable = false) var createdAt: LocalDateTime = LocalDateTime.now(),
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "audit_id")
    var auditId: Long? = null
}

interface AuditLogRepository : JpaRepository<AuditLogEntity, Long>

/** MyBatis 결과 행. 기본값이 모두 있어 no-arg 생성자가 생기고, MyBatis 가 setter 로 채운다. */
data class AuditLogRow(
    var auditId: Long = 0,
    var actor: String = "",
    var action: String = "",
    var entityType: String = "",
    var entityId: String = "",
    var detail: String? = null,
    var createdAt: LocalDateTime? = null,
)

data class AuditSearch(
    val actor: String? = null,
    val entityType: String? = null,
    val entityId: String? = null,
    val from: LocalDateTime? = null,
    val to: LocalDateTime? = null,
)

@Mapper
interface AuditMapper {
    fun search(@Param("q") q: AuditSearch, @Param("limit") limit: Int, @Param("offset") offset: Long): List<AuditLogRow>
    fun count(@Param("q") q: AuditSearch): Long
}

/**
 * 감사 로그 기록. 반드시 "변경과 같은 트랜잭션" 안에서 호출한다 (서비스 메서드의 @Transactional 안).
 * 변경은 성공했는데 로그만 빠지거나, 변경은 롤백됐는데 로그만 남는 일이 없게 하려는 것이다.
 */
@Service
class AuditService(
    private val repository: AuditLogRepository,
    private val mapper: AuditMapper,
    private val objectMapper: ObjectMapper,
) {
    fun record(actor: String, action: String, entityType: String, entityId: Any, detail: Any? = null) {
        val json = detail?.let { objectMapper.writeValueAsString(it) }?.take(4000)
        repository.save(AuditLogEntity(actor, action, entityType, entityId.toString(), json))
    }

    fun search(q: AuditSearch, page: PageRequestParams): PageResponse<AuditLogRow> =
        PageResponse(mapper.search(q, page.size, page.offset), page.page, page.size, mapper.count(q))
}

@RestController
@RequestMapping("/api/audit-logs")
class AuditController(private val service: AuditService) {
    @GetMapping
    fun search(
        @RequestParam(required = false) actor: String?,
        @RequestParam(required = false) entityType: String?,
        @RequestParam(required = false) entityId: String?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) from: LocalDateTime?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) to: LocalDateTime?,
        @RequestParam(required = false) page: Int?,
        @RequestParam(required = false) size: Int?,
    ) = service.search(AuditSearch(actor, entityType, entityId, from, to), PageRequestParams.of(page, size))
}
