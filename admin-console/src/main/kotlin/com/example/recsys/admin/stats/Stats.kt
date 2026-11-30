package com.example.recsys.admin.stats

import org.apache.ibatis.annotations.Mapper
import org.apache.ibatis.annotations.Param
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDateTime

data class SlotOverviewRow(
    var slotId: String = "",
    var displayName: String = "",
    var strategy: String = "",
    var enabled: Boolean = false,
    var activeCampaigns: Int = 0,
    var scheduledCampaigns: Int = 0,
    var activePins: Int = 0,
    var activeBoosts: Int = 0,
    var activeBlocks: Int = 0,
)

data class AuditActivityRow(var entityType: String = "", var action: String = "", var actor: String = "", var cnt: Long = 0, var lastAt: LocalDateTime? = null)

/** 운영 대시보드용 통계 (집계 SQL 이 주인공 → MyBatis) */
@Mapper
interface StatsMapper {
    fun slotOverview(@Param("now") now: LocalDateTime): List<SlotOverviewRow>
    fun auditActivity(@Param("since") since: LocalDateTime): List<AuditActivityRow>
}

@RestController
@RequestMapping("/api/stats")
class StatsController(private val mapper: StatsMapper) {
    /** 슬롯별로 지금 걸려 있는 캠페인/고정/부스트/제외 개수. "이 화면에 운영 개입이 얼마나 들어가 있나" */
    @GetMapping("/slots")
    fun slots() = mapper.slotOverview(LocalDateTime.now())

    /** 최근 N일 변경 활동 (누가 무엇을 얼마나 바꿨나) */
    @GetMapping("/audit-activity")
    fun auditActivity(@RequestParam(defaultValue = "7") days: Long) =
        mapper.auditActivity(LocalDateTime.now().minusDays(days.coerceIn(1, 90)))
}
