package com.example.recsys.admin

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/** @SpringBootTest + H2 인메모리. JPA 쓰기와 MyBatis 조회가 같은 DB/트랜잭션 위에서 맞물리는지 확인한다. */
@SpringBootTest(
    properties = [
        "spring.datasource.url=jdbc:h2:mem:admintest;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        "spring.sql.init.data-locations=classpath:db/admin-seed.sql,classpath:test-data.sql",
    ],
)
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD) // 테스트마다 깨끗한 DB
class AdminConsoleIntegrationTest {

    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var json: ObjectMapper

    private val campaignBody = """
        {"name":"겨울 기획전","slotId":"shop_main","startAt":"2026-01-01T00:00:00","endAt":"2099-01-01T00:00:00","priority":5,
         "targetPayTiers":["MID","WHALE"],
         "items":[{"itemId":1,"action":"PIN","pinPosition":1},{"itemId":2,"action":"BOOST","boostFactor":1.5},{"itemId":3,"action":"BLOCK"}]}
    """.trimIndent()

    private fun write(req: org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder, body: String? = null, actor: String = "alice"): ResultActions =
        mvc.perform(req.header("X-Admin-User", actor).contentType(MediaType.APPLICATION_JSON).apply { body?.let { content(it) } })

    private fun read(r: ResultActions): JsonNode = json.readTree(r.andReturn().response.contentAsString)

    @Test
    fun `캠페인 생성 - 조회 - 검색 - 서빙 설정 반영 - 감사 로그`() {
        val created = read(write(post("/api/campaigns"), campaignBody).andExpect(status().isCreated)
            .andExpect(jsonPath("$.status").value("ACTIVE")).andExpect(jsonPath("$.version").value(0)))
        val id = created["campaignId"].asLong()

        mvc.perform(get("/api/campaigns/$id")).andExpect(status().isOk).andExpect(jsonPath("$.items.length()").value(3))
        // MyBatis 검색: 상태 + 상품 역검색 + 액션별 집계
        mvc.perform(get("/api/campaigns").param("status", "ACTIVE").param("itemId", "3"))
            .andExpect(jsonPath("$.totalElements").value(1))
            .andExpect(jsonPath("$.content[0].pinCount").value(1))
            .andExpect(jsonPath("$.content[0].blockCount").value(1))
        mvc.perform(get("/api/campaigns").param("status", "ENDED")).andExpect(jsonPath("$.totalElements").value(0))

        val cfg = read(mvc.perform(get("/internal/serving-config")).andExpect(status().isOk).andExpect(header().exists("ETag")))
        assertThat(cfg["campaigns"]).hasSize(1)
        assertThat(cfg["campaigns"][0]["targetPayTiers"].map { it.asText() }).containsExactly("MID", "WHALE")
        assertThat(cfg["experiment"]["groups"].map { it["bucketTo"].asInt() }).containsExactly(49, 99) // 시드 실험 50/50

        mvc.perform(get("/api/audit-logs").param("entityType", "CAMPAIGN"))
            .andExpect(jsonPath("$.content[0].actor").value("alice"))
            .andExpect(jsonPath("$.content[0].action").value("CREATE"))
        mvc.perform(get("/api/stats/slots")).andExpect(status().isOk)
    }

    @Test
    fun `ETag 가 같으면 304, 설정이 바뀌면 새 버전`() {
        val etag = mvc.perform(get("/internal/serving-config")).andReturn().response.getHeader("ETag")!!
        mvc.perform(get("/internal/serving-config").header("If-None-Match", etag)).andExpect(status().isNotModified)
        write(post("/api/campaigns"), campaignBody).andExpect(status().isCreated)
        mvc.perform(get("/internal/serving-config").header("If-None-Match", etag)).andExpect(status().isOk)
    }

    @Test
    fun `낙관적 락 - 오래된 version 으로 수정하면 409`() {
        val id = read(write(post("/api/campaigns"), campaignBody))["campaignId"].asLong()
        val updated = campaignBody.replace("겨울 기획전", "겨울 기획전 v2").replace("}]}", "}],\"version\":0}")
        write(put("/api/campaigns/$id"), updated, actor = "alice").andExpect(status().isOk).andExpect(jsonPath("$.version").value(1))
        // bob 은 version 0 을 보고 있었다
        write(put("/api/campaigns/$id"), updated, actor = "bob").andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"))
    }

    @Test
    fun `검증 실패와 헤더 누락은 일관된 400`() {
        write(post("/api/campaigns"), campaignBody.replace("\"itemId\":3", "\"itemId\":999")).andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("INVALID_CAMPAIGN"))
        write(post("/api/campaigns"), """{"name":"","startAt":"2026-01-01T00:00:00","endAt":"2026-01-02T00:00:00"}""")
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"))
        mvc.perform(post("/api/campaigns").contentType(MediaType.APPLICATION_JSON).content(campaignBody))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("X-Admin-User")))
        mvc.perform(get("/api/campaigns/12345")).andExpect(status().isNotFound)
    }

    @Test
    fun `슬롯 수정 - 버전 검사, 잘못된 전략 거부`() {
        val slot = read(mvc.perform(get("/api/slots/shop_main")))
        val body = """{"displayName":"상점 메인","defaultSize":8,"maxPerCategory":2,"allowedCategories":["COSTUME"],"strategy":"bpr_mf",
            "rerankEnabled":true,"frequencyCap":3,"enabled":true,"version":${slot["version"].asLong()}}"""
        write(put("/api/slots/shop_main"), body).andExpect(status().isOk).andExpect(jsonPath("$.strategy").value("bpr_mf"))
        write(put("/api/slots/shop_main"), body).andExpect(status().isConflict) // 같은 version 재사용
        write(put("/api/slots/shop_main"), body.replace("bpr_mf", "magic").replace("\"version\":0", "\"version\":1"))
            .andExpect(status().isBadRequest)
    }

    /** 4단계 리뷰 #5 확인용: 할당 ID(slotId) + @Version 엔티티를 새로 만들 때 save() 가 persist 로 동작하는가 */
    @Test
    fun `슬롯 생성 - 새 slotId 는 201, 중복은 409`() {
        val body = """{"slotId":"event_banner","displayName":"이벤트 배너","defaultSize":5,"maxPerCategory":2,
            "allowedCategories":["PACKAGE"],"strategy":"popularity","rerankEnabled":false,"frequencyCap":0,"enabled":true}"""
        write(post("/api/slots"), body).andExpect(status().isCreated).andExpect(jsonPath("$.version").value(0))
        mvc.perform(get("/api/slots/event_banner")).andExpect(status().isOk).andExpect(jsonPath("$.strategy").value("popularity"))
        write(post("/api/slots"), body).andExpect(status().isConflict)
    }

    @Test
    fun `실험 - 동시에 하나만 RUNNING, 진행 중 수정 불가`() {
        val exp = read(write(post("/api/experiments"),
            """{"name":"rec-algo-v2","groups":[{"name":"control","algorithm":"popularity","trafficPercent":30},{"name":"mf","algorithm":"bpr_mf","trafficPercent":70}]}""")
            .andExpect(status().isCreated).andExpect(jsonPath("$.groups[1].bucketFrom").value(30)))
        val id = exp["experimentId"].asLong()
        write(post("/api/experiments/$id/start?version=0")).andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("ALREADY_RUNNING")) // 시드 실험이 RUNNING

        val seed = read(mvc.perform(get("/api/experiments")))["content"].first { it["name"].asText() == "rec-algo-v1" }
        write(post("/api/experiments/${seed["experimentId"]}/stop?version=${seed["version"]}")).andExpect(status().isOk)
        write(post("/api/experiments/$id/start?version=0")).andExpect(status().isOk).andExpect(jsonPath("$.status").value("RUNNING"))
        write(put("/api/experiments/$id"),
            """{"name":"rec-algo-v2","groups":[{"name":"a","algorithm":"popularity","trafficPercent":50},{"name":"b","algorithm":"item_cf","trafficPercent":50}],"version":1}""")
            .andExpect(status().isConflict).andExpect(jsonPath("$.code").value("INVALID_STATE"))

        val cfg = read(mvc.perform(get("/internal/serving-config")))
        assertThat(cfg["experiment"]["name"].asText()).isEqualTo("rec-algo-v2")
    }

    @Test
    fun `모델 버전 - 전환과 롤백, PURGED 버전은 거부`() {
        mvc.perform(get("/api/models")).andExpect(jsonPath("$.pointer.version").value("v2"))
            .andExpect(jsonPath("$.versions.totalElements").value(3))
        write(post("/api/models/v0/activate")).andExpect(status().isConflict).andExpect(jsonPath("$.code").value("NOT_ACTIVATABLE"))
        write(post("/api/models/rollback")).andExpect(status().isOk)
            .andExpect(jsonPath("$.version").value("v1")).andExpect(jsonPath("$.previousVersion").value("v2"))
        mvc.perform(get("/api/models/v2")).andExpect(jsonPath("$.status").value("RETIRED"))
        mvc.perform(get("/api/models/v1")).andExpect(jsonPath("$.status").value("ACTIVE")).andExpect(jsonPath("$.active").value(true))
        mvc.perform(get("/api/audit-logs").param("entityType", "MODEL_VERSION")).andExpect(jsonPath("$.content[0].entityId").value("v1"))
    }
}
