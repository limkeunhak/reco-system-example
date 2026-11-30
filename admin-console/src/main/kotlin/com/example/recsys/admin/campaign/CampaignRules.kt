package com.example.recsys.admin.campaign

import com.example.recsys.admin.slot.Catalog
import java.time.LocalDateTime

/**
 * 캠페인 입력 규칙 검증. 스프링·DB 의존이 없는 순수 함수라 단위 테스트가 쉽다.
 * DB 가 필요한 검증(슬롯 존재, 상품 존재)은 서비스에서 이 결과와 합친다.
 */
object CampaignRules {
    const val MAX_PIN_POSITION = 50
    const val MAX_BOOST = 10.0

    fun validate(req: CampaignRequest): List<String> {
        val errors = mutableListOf<String>()
        if (!req.endAt.isAfter(req.startAt)) errors += "endAt 은 startAt 보다 뒤여야 합니다"
        if (req.targetMinLevel != null && req.targetMaxLevel != null && req.targetMinLevel > req.targetMaxLevel)
            errors += "targetMinLevel 이 targetMaxLevel 보다 큽니다"
        req.targetPayTiers.filter { it !in Catalog.PAY_TIERS }.takeIf { it.isNotEmpty() }
            ?.let { errors += "알 수 없는 결제 등급: $it (가능: ${Catalog.PAY_TIERS})" }
        if (req.items.isEmpty()) errors += "items 가 비어 있습니다"

        req.items.forEach { i ->
            when (i.action) {
                CampaignAction.PIN -> if (i.pinPosition == null || i.pinPosition !in 1..MAX_PIN_POSITION)
                    errors += "PIN 상품 ${i.itemId}: pinPosition 은 1~$MAX_PIN_POSITION"
                CampaignAction.BOOST -> if (i.boostFactor == null || i.boostFactor <= 0 || i.boostFactor > MAX_BOOST)
                    errors += "BOOST 상품 ${i.itemId}: boostFactor 는 0 초과 $MAX_BOOST 이하"
                CampaignAction.BLOCK -> {}
            }
        }
        // 같은 위치에 두 상품을 고정하면 어느 쪽이 나갈지 모호하다
        req.items.filter { it.action == CampaignAction.PIN }.groupBy { it.pinPosition }
            .filter { it.value.size > 1 }.keys.forEach { errors += "pinPosition $it 에 상품이 여러 개입니다" }
        // 한 상품에 두 액션 (예: PIN 이면서 BLOCK) → 모순
        req.items.groupBy { it.itemId }.filter { it.value.size > 1 }.keys
            .forEach { errors += "상품 $it 이(가) 여러 번 들어 있습니다 (상품당 액션 하나)" }
        return errors
    }

    /** 운영자가 보는 상태. DB 에 저장하지 않고 시각으로 계산한다 (저장하면 배치로 갱신해야 해서 어긋난다). */
    fun status(enabled: Boolean, startAt: LocalDateTime, endAt: LocalDateTime, now: LocalDateTime): String = when {
        !enabled -> "DISABLED"
        now.isBefore(startAt) -> "SCHEDULED"
        now.isBefore(endAt) -> "ACTIVE"
        else -> "ENDED"
    }
}
