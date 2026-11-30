package com.example.recsys.admin

import com.example.recsys.admin.slot.SlotEntity
import jakarta.persistence.EntityManager
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.jpa.repository.support.JpaEntityInformationSupport

/**
 * 4단계 리뷰 #5 (Gemini 추정 → 확인됨): 할당 ID(slotId) + 원시 타입 @Version 이면 Spring Data 가 새 엔티티를 "기존" 으로 판단해
 * save() 가 persist 대신 merge 를 한다. merge 는 SELECT 후 INSERT 라 평소엔 동작하지만, 그 사이 다른 운영자가 같은 slotId 를 만들면
 * 그 행을 찾아 UPDATE 로 덮어쓸 수 있다. version 을 nullable 로 바꿔 "version == null = 새 엔티티" 로 판단되게 했다.
 */
@SpringBootTest(properties = ["spring.datasource.url=jdbc:h2:mem:slotnew;MODE=MySQL;DATABASE_TO_LOWER=TRUE"])
class SlotEntityNewnessTest {
    @Autowired lateinit var em: EntityManager

    @Test
    fun `새로 만든 SlotEntity 는 isNew = true (persist 경로)`() {
        val info = JpaEntityInformationSupport.getEntityInformation(SlotEntity::class.java, em)
        assertThat(info.isNew(SlotEntity(slotId = "brand_new"))).isTrue()
        assertThat(info.isNew(SlotEntity(slotId = "loaded").also { it.version = 0 })).isFalse()
    }
}
