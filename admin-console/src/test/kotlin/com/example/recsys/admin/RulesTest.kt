package com.example.recsys.admin

import com.example.recsys.admin.campaign.CampaignAction
import com.example.recsys.admin.campaign.CampaignItemRequest
import com.example.recsys.admin.campaign.CampaignRequest
import com.example.recsys.admin.campaign.CampaignRules
import com.example.recsys.admin.common.ConflictException
import com.example.recsys.admin.experiment.ExperimentGroupEntity
import com.example.recsys.admin.experiment.ExperimentRequest
import com.example.recsys.admin.experiment.ExperimentRules
import com.example.recsys.admin.experiment.ExperimentStatus
import com.example.recsys.admin.experiment.GroupRequest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.LocalDateTime

/** 스프링 없이 도는 순수 규칙 테스트 */
class RulesTest {
    private val t0 = LocalDateTime.of(2026, 12, 1, 0, 0)

    private fun campaign(vararg items: CampaignItemRequest, start: LocalDateTime = t0, end: LocalDateTime = t0.plusDays(7),
                         tiers: List<String> = emptyList(), minLv: Int? = null, maxLv: Int? = null) =
        CampaignRequest(name = "c", startAt = start, endAt = end, items = items.toList(), targetPayTiers = tiers,
            targetMinLevel = minLv, targetMaxLevel = maxLv)

    @Test
    fun `정상 캠페인은 오류가 없다`() {
        val req = campaign(
            CampaignItemRequest(1, CampaignAction.PIN, pinPosition = 1),
            CampaignItemRequest(2, CampaignAction.BOOST, boostFactor = 1.5),
            CampaignItemRequest(3, CampaignAction.BLOCK),
        )
        assertThat(CampaignRules.validate(req)).isEmpty()
    }

    @Test
    fun `기간 역전, 등급 오타, 레벨 범위 역전을 잡는다`() {
        val errors = CampaignRules.validate(
            campaign(CampaignItemRequest(1, CampaignAction.BLOCK), start = t0, end = t0, tiers = listOf("VIP"), minLv = 50, maxLv = 10),
        )
        assertThat(errors).hasSize(3)
        assertThat(errors.joinToString()).contains("endAt").contains("VIP").contains("targetMinLevel")
    }

    @Test
    fun `PIN 위치 누락과 중복, BOOST 범위, 한 상품 두 액션을 잡는다`() {
        val errors = CampaignRules.validate(
            campaign(
                CampaignItemRequest(1, CampaignAction.PIN, pinPosition = 2),
                CampaignItemRequest(2, CampaignAction.PIN, pinPosition = 2),
                CampaignItemRequest(3, CampaignAction.PIN),
                CampaignItemRequest(4, CampaignAction.BOOST, boostFactor = 11.0),
                CampaignItemRequest(1, CampaignAction.BLOCK),
            ),
        )
        assertThat(errors.joinToString())
            .contains("pinPosition 2 에 상품이 여러 개")
            .contains("PIN 상품 3")
            .contains("BOOST 상품 4")
            .contains("상품 1 이(가) 여러 번")
    }

    @Test
    fun `캠페인 상태는 시각으로 계산한다`() {
        assertThat(CampaignRules.status(true, t0, t0.plusDays(1), t0.minusSeconds(1))).isEqualTo("SCHEDULED")
        assertThat(CampaignRules.status(true, t0, t0.plusDays(1), t0)).isEqualTo("ACTIVE")
        assertThat(CampaignRules.status(true, t0, t0.plusDays(1), t0.plusDays(1))).isEqualTo("ENDED") // 종료 시각은 미포함
        assertThat(CampaignRules.status(false, t0, t0.plusDays(1), t0)).isEqualTo("DISABLED")
    }

    @Test
    fun `실험 비율 합과 알고리즘을 검사하고 버킷 구간으로 바꾼다`() {
        val bad = ExperimentRequest("exp-1", groups = listOf(GroupRequest("a", "popularity", 30), GroupRequest("b", "magic", 30)))
        assertThat(ExperimentRules.validate(bad).joinToString()).contains("합은 100").contains("magic")

        val groups = listOf(ExperimentGroupEntity("a", "popularity", 20, 0), ExperimentGroupEntity("b", "item_cf", 80, 1))
        val buckets = ExperimentRules.toBuckets(groups)
        assertThat(buckets.map { it.bucketFrom to it.bucketTo }).containsExactly(0 to 19, 20 to 99)
    }

    @Test
    fun `실험 상태 전이는 DRAFT-RUNNING-STOPPED 한 방향`() {
        ExperimentRules.requireTransition(ExperimentStatus.DRAFT, ExperimentStatus.RUNNING)
        ExperimentRules.requireTransition(ExperimentStatus.RUNNING, ExperimentStatus.STOPPED)
        assertThatThrownBy { ExperimentRules.requireTransition(ExperimentStatus.STOPPED, ExperimentStatus.RUNNING) }
            .isInstanceOf(ConflictException::class.java)
        assertThatThrownBy { ExperimentRules.requireTransition(ExperimentStatus.DRAFT, ExperimentStatus.STOPPED) }
            .isInstanceOf(ConflictException::class.java)
    }
}
