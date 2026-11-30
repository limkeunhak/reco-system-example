package com.example.recsys.admin.internal

import com.example.recsys.admin.campaign.CampaignRepository
import com.example.recsys.admin.experiment.ExperimentRules
import com.example.recsys.admin.experiment.ExperimentService
import com.example.recsys.admin.slot.Catalog
import com.example.recsys.admin.slot.SlotRepository
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import java.security.MessageDigest
import java.time.LocalDateTime

// recommend-api 와 주고받는 계약(JSON). 필드 이름을 바꾸면 recommend-api 의 ServingConfig 도 같이 바꿔야 한다.
data class SlotConfig(
    val slotId: String, val displayName: String, val defaultSize: Int, val maxPerCategory: Int,
    val allowedCategories: List<String>, val strategy: String, val rerankEnabled: Boolean, val frequencyCap: Int, val enabled: Boolean,
)

data class CampaignItemConfig(val itemId: Long, val action: String, val pinPosition: Int?, val boostFactor: Double?)

data class CampaignConfig(
    val campaignId: Long, val name: String, val slotId: String?, val startAt: LocalDateTime, val endAt: LocalDateTime,
    val priority: Int, val targetMinLevel: Int?, val targetMaxLevel: Int?, val targetPayTiers: List<String>,
    val items: List<CampaignItemConfig>,
)

data class GroupConfig(val name: String, val algorithm: String, val bucketFrom: Int, val bucketTo: Int)

data class ExperimentConfig(val name: String, val salt: String, val groups: List<GroupConfig>)

data class ServingConfigBody(val slots: List<SlotConfig>, val campaigns: List<CampaignConfig>, val experiment: ExperimentConfig?)

data class ServingConfigResponse(val configVersion: String, val generatedAt: LocalDateTime, val slots: List<SlotConfig>,
                                 val campaigns: List<CampaignConfig>, val experiment: ExperimentConfig?)

/**
 * recommend-api 가 읽어 가는 "서빙 설정 스냅샷".
 *
 * 왜 recommend-api 가 admin DB 를 직접 읽지 않고 API 를 거치나?
 *  - 테이블 구조를 바꿔도 이 계약(JSON)만 지키면 서빙 쪽은 몰라도 된다 (서비스 경계).
 *  - 서빙 서버 수십 대가 매 요청마다 운영 DB 를 치지 않게 한다: 몇 초마다 스냅샷 하나만 가져간다.
 *  - ETag 로 바뀐 게 없으면 304 (본문 없음) → 폴링 비용이 거의 없다.
 *
 * 아직 시작 안 한(SCHEDULED) 캠페인도 내려준다. recommend-api 가 요청 시각으로 기간을 판단하므로
 * 10:00 시작 캠페인이 폴링 주기와 상관없이 정확히 10:00 에 켜진다.
 */
@Service
class ServingConfigService(
    private val slots: SlotRepository,
    private val campaigns: CampaignRepository,
    private val experiments: ExperimentService,
    private val objectMapper: ObjectMapper,
) {
    @Transactional(readOnly = true)
    fun snapshot(now: LocalDateTime = LocalDateTime.now()): ServingConfigResponse {
        val body = ServingConfigBody(
            slots = slots.findAll().sortedBy { it.slotId }.map {
                SlotConfig(it.slotId, it.displayName, it.defaultSize, it.maxPerCategory, Catalog.splitCsv(it.allowedCategories),
                    it.strategy, it.rerankEnabled, it.frequencyCap, it.enabled)
            },
            campaigns = campaigns.findServable(now).map { c ->
                CampaignConfig(c.campaignId!!, c.name, c.slotId, c.startAt, c.endAt, c.priority, c.targetMinLevel, c.targetMaxLevel,
                    Catalog.splitCsv(c.targetPayTiers),
                    c.items.sortedBy { it.id }.map { CampaignItemConfig(it.itemId, it.action.name, it.pinPosition, it.boostFactor) })
            },
            experiment = experiments.running()?.let { e ->
                ExperimentConfig(e.name, e.salt, ExperimentRules.toBuckets(e.groups).map { GroupConfig(it.name, it.algorithm, it.bucketFrom, it.bucketTo) })
            },
        )
        // 내용이 같으면 같은 버전 문자열 → ETag
        val digest = MessageDigest.getInstance("SHA-256").digest(objectMapper.writeValueAsBytes(body))
        val version = digest.take(8).joinToString("") { "%02x".format(it) }
        return ServingConfigResponse(version, now, body.slots, body.campaigns, body.experiment)
    }
}

@RestController
class ServingConfigController(private val service: ServingConfigService) {
    @GetMapping("/internal/serving-config")
    fun get(@RequestHeader(HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?): ResponseEntity<ServingConfigResponse> {
        val snap = service.snapshot()
        val etag = "\"${snap.configVersion}\""
        if (ifNoneMatch == etag) return ResponseEntity.status(HttpStatus.NOT_MODIFIED).eTag(etag).build()
        return ResponseEntity.ok().eTag(etag).body(snap)
    }
}
