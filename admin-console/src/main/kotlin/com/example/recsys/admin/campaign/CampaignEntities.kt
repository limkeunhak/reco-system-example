package com.example.recsys.admin.campaign

import jakarta.persistence.CascadeType
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.OneToMany
import jakarta.persistence.Table
import jakarta.persistence.Version
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.LocalDateTime

enum class CampaignAction { PIN, BOOST, BLOCK }

/**
 * 캠페인 = 기간 + 대상 + 상품별 액션.
 * 캠페인과 상품 목록은 "항상 같이 저장/삭제" 되는 한 덩어리(애그리거트)라서 JPA 연관관계(cascade + orphanRemoval)가 잘 맞는다.
 * items 를 통째로 바꾸면 빠진 행은 DELETE, 새 행은 INSERT 를 JPA 가 알아서 만든다.
 */
@Entity
@Table(name = "campaign")
class CampaignEntity(
    var name: String = "",
    @Column(name = "slot_id") var slotId: String? = null,
    @Column(name = "start_at") var startAt: LocalDateTime = LocalDateTime.now(),
    @Column(name = "end_at") var endAt: LocalDateTime = LocalDateTime.now(),
    var enabled: Boolean = true,
    var priority: Int = 0,
    @Column(name = "target_min_level") var targetMinLevel: Int? = null,
    @Column(name = "target_max_level") var targetMaxLevel: Int? = null,
    @Column(name = "target_pay_tiers") var targetPayTiers: String = "",
    @Column(name = "created_at") var createdAt: LocalDateTime = LocalDateTime.now(),
    @Column(name = "updated_at") var updatedAt: LocalDateTime = LocalDateTime.now(),
    @Column(name = "updated_by") var updatedBy: String = "",
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "campaign_id")
    var campaignId: Long? = null

    @Version
    var version: Long = 0

    @OneToMany(mappedBy = "campaign", cascade = [CascadeType.ALL], orphanRemoval = true)
    var items: MutableList<CampaignItemEntity> = mutableListOf()

    /** 연관관계 편의 메서드: 양쪽(campaign.items, item.campaign)을 항상 같이 맞춘다 */
    fun replaceItems(newItems: List<CampaignItemEntity>) {
        items.clear()
        newItems.forEach { it.campaign = this; items.add(it) }
    }
}

@Entity
@Table(name = "campaign_item")
class CampaignItemEntity(
    @Column(name = "item_id") var itemId: Long = 0,
    @Enumerated(EnumType.STRING) var action: CampaignAction = CampaignAction.PIN,
    @Column(name = "pin_position") var pinPosition: Int? = null,
    @Column(name = "boost_factor") var boostFactor: Double? = null,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    /** LAZY: 상품 행을 읽을 때마다 캠페인을 같이 읽지 않는다 */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "campaign_id", nullable = false)
    var campaign: CampaignEntity? = null
}

interface CampaignRepository : JpaRepository<CampaignEntity, Long> {
    /**
     * 서빙 설정용: 아직 끝나지 않은 활성 캠페인 + 상품을 한 번에 (fetch join).
     * fetch join 없이 c.items 에 접근하면 캠페인 수만큼 추가 SELECT 가 나간다 (N+1 문제).
     */
    @Query("select distinct c from CampaignEntity c left join fetch c.items where c.enabled = true and c.endAt > :now order by c.campaignId")
    fun findServable(@Param("now") now: LocalDateTime): List<CampaignEntity>
}
