package com.example.recsys.admin.campaign

import com.example.recsys.admin.audit.AuditService
import com.example.recsys.admin.common.BadRequestException
import com.example.recsys.admin.common.NotFoundException
import com.example.recsys.admin.common.PageRequestParams
import com.example.recsys.admin.common.PageResponse
import com.example.recsys.admin.common.checkVersion
import com.example.recsys.admin.slot.Catalog
import com.example.recsys.admin.slot.SlotRepository
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.Size
import org.apache.ibatis.annotations.Mapper
import org.apache.ibatis.annotations.Param
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.DeleteMapping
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

// ───────── DTO ─────────

data class CampaignItemRequest(
    @field:Positive val itemId: Long,
    @field:NotNull val action: CampaignAction,
    val pinPosition: Int? = null,
    val boostFactor: Double? = null,
)

data class CampaignRequest(
    @field:NotBlank @field:Size(max = 100) val name: String,
    val slotId: String? = null,
    @field:NotNull val startAt: LocalDateTime,
    @field:NotNull val endAt: LocalDateTime,
    val enabled: Boolean = true,
    val priority: Int = 0,
    val targetMinLevel: Int? = null,
    val targetMaxLevel: Int? = null,
    val targetPayTiers: List<String> = emptyList(),
    @field:Valid @field:Size(max = 100) val items: List<CampaignItemRequest> = emptyList(),
    val version: Long? = null,
)

data class CampaignItemResponse(val itemId: Long, val action: CampaignAction, val pinPosition: Int?, val boostFactor: Double?)

data class CampaignResponse(
    val campaignId: Long, val name: String, val slotId: String?, val startAt: LocalDateTime, val endAt: LocalDateTime,
    val enabled: Boolean, val status: String, val priority: Int, val targetMinLevel: Int?, val targetMaxLevel: Int?,
    val targetPayTiers: List<String>, val items: List<CampaignItemResponse>, val version: Long,
    val updatedAt: LocalDateTime, val updatedBy: String,
) {
    companion object {
        fun of(e: CampaignEntity, now: LocalDateTime = LocalDateTime.now()) = CampaignResponse(
            e.campaignId!!, e.name, e.slotId, e.startAt, e.endAt, e.enabled, CampaignRules.status(e.enabled, e.startAt, e.endAt, now),
            e.priority, e.targetMinLevel, e.targetMaxLevel, Catalog.splitCsv(e.targetPayTiers),
            e.items.map { CampaignItemResponse(it.itemId, it.action, it.pinPosition, it.boostFactor) }, e.version, e.updatedAt, e.updatedBy,
        )
    }
}

/** MyBatis 검색 결과 행 (목록 화면용 요약: 상품 수를 액션별로 집계) */
data class CampaignSummaryRow(
    var campaignId: Long = 0,
    var name: String = "",
    var slotId: String? = null,
    var startAt: LocalDateTime? = null,
    var endAt: LocalDateTime? = null,
    var enabled: Boolean = false,
    var priority: Int = 0,
    var status: String = "",
    var pinCount: Int = 0,
    var boostCount: Int = 0,
    var blockCount: Int = 0,
    var updatedAt: LocalDateTime? = null,
    var updatedBy: String = "",
)

data class CampaignSearch(
    val status: String? = null,   // ACTIVE | SCHEDULED | ENDED | DISABLED
    val slotId: String? = null,
    val keyword: String? = null,
    val itemId: Long? = null,     // 이 상품을 다루는 캠페인 찾기 ("이 상품 왜 고정돼 있지?" 문의 대응)
    val now: LocalDateTime = LocalDateTime.now(),
)

/**
 * 캠페인 목록 검색은 MyBatis: 조건 조합이 많고(상태는 시각 계산, 상품 ID 로 역검색), 액션별 개수 집계가 들어간다.
 * 이런 "화면용 조회" 를 JPA 엔티티로 하면 N+1 이나 메모리 집계가 생기기 쉽다.
 */
@Mapper
interface CampaignQueryMapper {
    fun search(@Param("q") q: CampaignSearch, @Param("limit") limit: Int, @Param("offset") offset: Long): List<CampaignSummaryRow>
    fun count(@Param("q") q: CampaignSearch): Long

    /** pipeline 이 소유한 item 테이블에서 존재하는 ID 만 돌려준다 */
    fun existingItemIds(@Param("ids") ids: Collection<Long>): List<Long>
}

// ───────── Service ─────────

@Service
class CampaignService(
    private val repository: CampaignRepository,
    private val slots: SlotRepository,
    private val queries: CampaignQueryMapper,
    private val audit: AuditService,
) {
    @Transactional(readOnly = true)
    fun get(id: Long): CampaignResponse = CampaignResponse.of(find(id))

    @Transactional(readOnly = true)
    fun search(q: CampaignSearch, page: PageRequestParams) =
        PageResponse(queries.search(q, page.size, page.offset), page.page, page.size, queries.count(q))

    @Transactional
    fun create(req: CampaignRequest, actor: String): CampaignResponse {
        validate(req)
        val e = CampaignEntity(createdAt = LocalDateTime.now())
        apply(e, req, actor)
        val saved = repository.saveAndFlush(e)
        audit.record(actor, "CREATE", "CAMPAIGN", saved.campaignId!!, req)
        return CampaignResponse.of(saved)
    }

    @Transactional
    fun update(id: Long, req: CampaignRequest, actor: String): CampaignResponse {
        val e = find(id)
        checkVersion("캠페인 $id", e.version, req.version ?: throw BadRequestException("INVALID_ARGUMENT", "수정 시 version 은 필수입니다"))
        validate(req)
        val before = CampaignResponse.of(e)
        apply(e, req, actor)
        repository.saveAndFlush(e)
        audit.record(actor, "UPDATE", "CAMPAIGN", id, mapOf("before" to before, "after" to req))
        return CampaignResponse.of(e)
    }

    /** 켜기/끄기만 하는 빠른 조작 (긴급 중단). 이것도 버전 검사를 한다. */
    @Transactional
    fun setEnabled(id: Long, enabled: Boolean, version: Long, actor: String): CampaignResponse {
        val e = find(id)
        checkVersion("캠페인 $id", e.version, version)
        e.enabled = enabled
        e.updatedAt = LocalDateTime.now()
        e.updatedBy = actor
        repository.saveAndFlush(e)
        audit.record(actor, if (enabled) "ENABLE" else "DISABLE", "CAMPAIGN", id)
        return CampaignResponse.of(e)
    }

    @Transactional
    fun delete(id: Long, version: Long, actor: String) {
        val e = find(id)
        checkVersion("캠페인 $id", e.version, version)
        audit.record(actor, "DELETE", "CAMPAIGN", id, CampaignResponse.of(e))
        repository.delete(e)
    }

    private fun find(id: Long) = repository.findById(id).orElseThrow { NotFoundException("캠페인", id) }

    private fun validate(req: CampaignRequest) {
        val errors = CampaignRules.validate(req).toMutableList()
        if (req.slotId != null && !slots.existsById(req.slotId)) errors += "없는 슬롯: ${req.slotId}"
        val ids = req.items.map { it.itemId }.toSet()
        if (ids.isNotEmpty()) {
            val missing = ids - queries.existingItemIds(ids).toSet()
            if (missing.isNotEmpty()) errors += "없는 상품: ${missing.sorted()}"
        }
        if (errors.isNotEmpty()) throw CampaignValidationException(errors)
    }

    private fun apply(e: CampaignEntity, req: CampaignRequest, actor: String) {
        e.name = req.name
        e.slotId = req.slotId
        e.startAt = req.startAt
        e.endAt = req.endAt
        e.enabled = req.enabled
        e.priority = req.priority
        e.targetMinLevel = req.targetMinLevel
        e.targetMaxLevel = req.targetMaxLevel
        e.targetPayTiers = req.targetPayTiers.joinToString(",")
        e.replaceItems(req.items.map { CampaignItemEntity(it.itemId, it.action, it.pinPosition, it.boostFactor) })
        e.updatedAt = LocalDateTime.now()
        e.updatedBy = actor
    }
}

class CampaignValidationException(val errors: List<String>) :
    com.example.recsys.admin.common.ApiException(HttpStatus.BAD_REQUEST, "INVALID_CAMPAIGN", "캠페인 규칙 위반: ${errors.joinToString(" / ")}")

// ───────── Controller ─────────

@RestController
@RequestMapping("/api/campaigns")
class CampaignController(private val service: CampaignService) {

    @GetMapping
    fun search(
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) slotId: String?,
        @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) itemId: Long?,
        @RequestParam(required = false) page: Int?,
        @RequestParam(required = false) size: Int?,
    ) = service.search(CampaignSearch(status, slotId, keyword, itemId), PageRequestParams.of(page, size))

    @GetMapping("/{id}") fun get(@PathVariable id: Long) = service.get(id)

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@RequestHeader("X-Admin-User") actor: String, @Valid @RequestBody req: CampaignRequest) = service.create(req, actor)

    @PutMapping("/{id}")
    fun update(@RequestHeader("X-Admin-User") actor: String, @PathVariable id: Long, @Valid @RequestBody req: CampaignRequest) =
        service.update(id, req, actor)

    @PostMapping("/{id}/enable")
    fun enable(@RequestHeader("X-Admin-User") actor: String, @PathVariable id: Long, @RequestParam version: Long) =
        service.setEnabled(id, true, version, actor)

    @PostMapping("/{id}/disable")
    fun disable(@RequestHeader("X-Admin-User") actor: String, @PathVariable id: Long, @RequestParam version: Long) =
        service.setEnabled(id, false, version, actor)

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun delete(@RequestHeader("X-Admin-User") actor: String, @PathVariable id: Long, @RequestParam version: Long) =
        service.delete(id, version, actor)
}
