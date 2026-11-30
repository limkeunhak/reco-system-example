package com.example.recsys.admin.slot

import com.example.recsys.admin.audit.AuditService
import com.example.recsys.admin.common.BadRequestException
import com.example.recsys.admin.common.ConflictException
import com.example.recsys.admin.common.NotFoundException
import com.example.recsys.admin.common.checkVersion
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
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
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDateTime

/** 서빙 쪽과 공유하는 값 목록. 오타가 그대로 저장되면 recommend-api 에서 조용히 무시되므로 여기서 막는다. */
object Catalog {
    val CATEGORIES = setOf("COSTUME", "WEAPON_ENHANCE", "PACKAGE", "CONSUMABLE", "PET", "MOUNT")
    val ALGORITHMS = setOf("popularity", "item_cf", "bpr_mf")
    val STRATEGIES = ALGORITHMS + "EXPERIMENT"
    val PAY_TIERS = setOf("NONE", "LOW", "MID", "WHALE")

    fun splitCsv(s: String?): List<String> = s.orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }
}

/** 추천 지면. 운영자가 "이 화면엔 어떤 전략으로 몇 개, 어떤 카테고리만" 을 정한다. */
@Entity
@Table(name = "rec_slot")
class SlotEntity(
    @Id @Column(name = "slot_id") var slotId: String = "",
    @Column(name = "display_name") var displayName: String = "",
    @Column(name = "default_size") var defaultSize: Int = 10,
    @Column(name = "max_per_category") var maxPerCategory: Int = 3,
    @Column(name = "allowed_categories") var allowedCategories: String = "",
    var strategy: String = "EXPERIMENT",
    @Column(name = "rerank_enabled") var rerankEnabled: Boolean = false,
    @Column(name = "frequency_cap") var frequencyCap: Int = 0,
    var enabled: Boolean = true,
    @Column(name = "updated_at") var updatedAt: LocalDateTime = LocalDateTime.now(),
    @Column(name = "updated_by") var updatedBy: String = "",
) {
    /**
     * 낙관적 락. UPDATE ... WHERE version = ? 로 실행되고, 0건이면 ObjectOptimisticLockingFailureException.
     *
     * nullable 인 이유 (4단계 리뷰 #5): slotId 는 우리가 정하는 ID(할당 ID)라 "id == null 이면 새 엔티티" 판단을 쓸 수 없다.
     * Spring Data 는 그 경우 version 으로 판단하는데, 원시 타입(Long = 0)이면 판단할 수 없어 기존 엔티티로 보고
     * save() 가 persist 대신 merge(SELECT → INSERT 또는 UPDATE)를 한다. 동시에 같은 slotId 를 만들면 merge 가 남의 행을 덮어쓸 수 있다.
     * version == null → 새 엔티티 → persist (같은 ID 가 있으면 PK 위반 → 409). persist 하면 Hibernate 가 0 으로 채운다.
     */
    @Version
    var version: Long? = null
}

interface SlotRepository : JpaRepository<SlotEntity, String>

data class SlotRequest(
    @field:Pattern(regexp = "[a-z0-9_]{2,32}", message = "소문자/숫자/_ 2~32자") val slotId: String? = null,
    @field:NotBlank @field:Size(max = 100) val displayName: String,
    @field:Min(1) @field:Max(50) val defaultSize: Int,
    @field:Min(0) @field:Max(50) val maxPerCategory: Int,
    val allowedCategories: List<String> = emptyList(),
    @field:NotBlank val strategy: String,
    val rerankEnabled: Boolean = false,
    @field:Min(0) @field:Max(100) val frequencyCap: Int = 0,
    val enabled: Boolean = true,
    /** 수정 시 필수: 조회했던 버전 */
    val version: Long? = null,
)

data class SlotResponse(
    val slotId: String, val displayName: String, val defaultSize: Int, val maxPerCategory: Int,
    val allowedCategories: List<String>, val strategy: String, val rerankEnabled: Boolean,
    val frequencyCap: Int, val enabled: Boolean, val version: Long, val updatedAt: LocalDateTime, val updatedBy: String,
) {
    companion object {
        fun of(e: SlotEntity) = SlotResponse(
            e.slotId, e.displayName, e.defaultSize, e.maxPerCategory, Catalog.splitCsv(e.allowedCategories),
            e.strategy, e.rerankEnabled, e.frequencyCap, e.enabled, e.version ?: 0, e.updatedAt, e.updatedBy,
        )
    }
}

@Service
class SlotService(private val repository: SlotRepository, private val audit: AuditService) {

    @Transactional(readOnly = true)
    fun list(): List<SlotResponse> = repository.findAll().sortedBy { it.slotId }.map(SlotResponse::of)

    @Transactional(readOnly = true)
    fun get(slotId: String): SlotResponse = SlotResponse.of(find(slotId))

    @Transactional
    fun create(req: SlotRequest, actor: String): SlotResponse {
        val id = req.slotId ?: throw BadRequestException("INVALID_ARGUMENT", "slotId 는 필수입니다")
        if (repository.existsById(id)) throw ConflictException("DUPLICATE", "이미 있는 슬롯입니다: $id")
        validate(req)
        val e = SlotEntity(slotId = id).also { apply(it, req, actor) }
        val saved = repository.saveAndFlush(e) // persist + 즉시 INSERT → 중복 slotId 는 여기서 PK 위반(409)
        audit.record(actor, "CREATE", "SLOT", id, req)
        return SlotResponse.of(saved)
    }

    @Transactional
    fun update(slotId: String, req: SlotRequest, actor: String): SlotResponse {
        val e = find(slotId)
        checkVersion("슬롯 $slotId", e.version ?: 0, req.version ?: throw BadRequestException("INVALID_ARGUMENT", "수정 시 version 은 필수입니다"))
        validate(req)
        val before = SlotResponse.of(e)
        apply(e, req, actor)
        // save 없이도 트랜잭션 종료 시 변경 감지(dirty checking)로 UPDATE 된다. flush 해서 version 을 응답에 반영.
        repository.saveAndFlush(e)
        audit.record(actor, "UPDATE", "SLOT", slotId, mapOf("before" to before, "after" to req))
        return SlotResponse.of(e)
    }

    private fun find(slotId: String) = repository.findById(slotId).orElseThrow { NotFoundException("슬롯", slotId) }

    private fun validate(req: SlotRequest) {
        if (req.strategy !in Catalog.STRATEGIES) throw BadRequestException("INVALID_ARGUMENT", "strategy 는 ${Catalog.STRATEGIES} 중 하나")
        val bad = req.allowedCategories.filter { it !in Catalog.CATEGORIES }
        if (bad.isNotEmpty()) throw BadRequestException("INVALID_ARGUMENT", "알 수 없는 카테고리: $bad")
    }

    private fun apply(e: SlotEntity, req: SlotRequest, actor: String) {
        e.displayName = req.displayName
        e.defaultSize = req.defaultSize
        e.maxPerCategory = req.maxPerCategory
        e.allowedCategories = req.allowedCategories.joinToString(",")
        e.strategy = req.strategy
        e.rerankEnabled = req.rerankEnabled
        e.frequencyCap = req.frequencyCap
        e.enabled = req.enabled
        e.updatedAt = LocalDateTime.now()
        e.updatedBy = actor
    }
}

@RestController
@RequestMapping("/api/slots")
class SlotController(private val service: SlotService) {
    @GetMapping fun list() = service.list()

    @GetMapping("/{slotId}") fun get(@PathVariable slotId: String) = service.get(slotId)

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@RequestHeader("X-Admin-User") actor: String, @Valid @RequestBody req: SlotRequest) = service.create(req, actor)

    @PutMapping("/{slotId}")
    fun update(@RequestHeader("X-Admin-User") actor: String, @PathVariable slotId: String, @Valid @RequestBody req: SlotRequest) =
        service.update(slotId, req, actor)
}
