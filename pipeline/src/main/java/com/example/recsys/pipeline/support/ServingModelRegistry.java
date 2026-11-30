package com.example.recsys.pipeline.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** 서빙 DB 의 모델 버전 관리: 활성 버전 전환(블루/그린), 롤백, 오래된 버전 정리. */
@Component
public class ServingModelRegistry {

    private static final Logger log = LoggerFactory.getLogger(ServingModelRegistry.class);
    private static final List<String> VERSIONED_TABLES = List.of("rec_popular_item", "rec_item_similarity", "rec_user_candidate");

    private final JdbcTemplate serving;
    private final TransactionTemplate tx;
    private final ModelFiles modelFiles;

    public ServingModelRegistry(JdbcTemplate serving, TransactionTemplate tx, ModelFiles modelFiles) {
        this.serving = serving;
        this.tx = tx;
        this.modelFiles = modelFiles;
    }

    public void ensureSchema() throws IOException {
        String ddl = new ClassPathResource("db/serving-schema.sql").getContentAsString(StandardCharsets.UTF_8);
        SqlScripts.execute(serving, ddl);
    }

    public Optional<String> activeVersion() {
        return serving.queryForList("SELECT version FROM active_model_version WHERE id = 1", String.class).stream().findFirst();
    }

    /**
     * 활성 버전을 원자적으로 교체한다. 반환값 = 이전 활성 버전 (없으면 null).
     *
     * <p>한 트랜잭션 안에서 포인터 행을 잠그고(FOR UPDATE) 바꾸므로, 두 배치가 동시에 publish 해도 꼬이지 않는다.
     * API 는 이 한 행만 보고 어떤 버전 데이터를 읽을지 결정하므로 "전환" 은 이 UPDATE 한 번이다.
     */
    public String activate(String version, String reason) {
        String prev = tx.execute(status -> switchInTx(version, reason));
        // DB 커밋 후에 파일 포인터를 바꾼다. (반대 순서면 DB 실패 시 파일만 새 버전을 가리킨다)
        setCurrentQuietly(version);
        return prev;
    }

    /**
     * 직전 버전으로 되돌린다. "대상 확인 → 전환" 을 한 트랜잭션 + 포인터 잠금 안에서 한다 (1단계 리뷰 #7).
     * 예전에는 확인과 전환이 다른 트랜잭션이라, 그 사이 publish 가 끼어들면 엉뚱한 버전으로 돌아갈 수 있었다.
     */
    public String rollback() {
        String target = tx.execute(status -> {
            var row = serving.queryForList("SELECT version, previous_version FROM active_model_version WHERE id = 1 FOR UPDATE");
            if (row.isEmpty() || row.get(0).get("previous_version") == null) {
                throw new IllegalStateException("되돌릴 이전 버전이 없습니다");
            }
            String t = (String) row.get(0).get("previous_version");
            Long rows = serving.queryForObject("SELECT COUNT(*) FROM rec_popular_item WHERE model_version = ?", Long.class, t);
            if (rows == null || rows == 0) throw new IllegalStateException("이전 버전 " + t + " 의 데이터가 이미 정리되었습니다");
            switchInTx(t, "rollback");
            return t;
        });
        setCurrentQuietly(target);
        return target;
    }

    /**
     * CURRENT 갱신 실패는 전환을 되돌리지 않는다: 진실은 DB 포인터이고, recommend-api 는 요청마다 서빙 버전을 model-server 에 보내므로
     * CURRENT 는 model-server 재시작 때의 기본값일 뿐이다. 실패를 예외로 올리면 이미 커밋된 전환이 "실패" 로 보이는 게 더 위험하다.
     */
    private void setCurrentQuietly(String version) {
        try {
            modelFiles.setCurrent(version);
        } catch (RuntimeException e) {
            log.error("  data/models/CURRENT 갱신 실패 (DB 전환은 완료됨, model-server 는 요청 버전으로 로드): {}", e.toString());
        }
    }

    /** 트랜잭션 안에서만 호출: 포인터 잠금 → 교체 → 상태 갱신 */
    private String switchInTx(String version, String reason) {
        List<String> cur = serving.queryForList("SELECT version FROM active_model_version WHERE id = 1 FOR UPDATE", String.class);
        String previous = cur.isEmpty() ? null : cur.get(0);
        if (previous == null) {
            serving.update("INSERT INTO active_model_version (id, version, previous_version, switched_at) VALUES (1, ?, NULL, CURRENT_TIMESTAMP)", version);
        } else {
            serving.update("UPDATE active_model_version SET version = ?, previous_version = ?, switched_at = CURRENT_TIMESTAMP WHERE id = 1",
                    version, previous);
            serving.update("UPDATE model_version SET status = 'RETIRED' WHERE version = ? AND version <> ?", previous, version);
        }
        serving.update("UPDATE model_version SET status = 'ACTIVE', activated_at = CURRENT_TIMESTAMP, note = ? WHERE version = ?",
                reason, version);
        log.info("  활성 버전 전환: {} → {} ({})", previous, version, reason);
        return previous;
    }

    /** 배포하지 않을 버전을 FAILED 로 표시하고 추천 데이터를 지운다 (메타데이터와 사유는 남김) */
    public void markFailed(String version, String note) {
        serving.update("UPDATE model_version SET status = 'FAILED', note = ? WHERE version = ?",
                note.length() > 1000 ? note.substring(0, 1000) : note, version);
        deleteRows(version);
        modelFiles.delete(version);
    }

    /**
     * 과거 버전 정리. 반환값 = 정리한 버전 수.
     * <ul>
     *   <li>FAILED 버전: 서빙될 일이 없으므로 추천 데이터를 바로 지운다 (메타데이터와 실패 사유는 남김).
     *       그래야 실패한 버전이 "보관 개수" 를 차지해 롤백 가능한 정상 버전을 밀어내지 않는다.</li>
     *   <li>정상 버전: 최근 keep 개 + 활성/직전 버전만 남기고 나머지는 데이터 삭제 후 PURGED 로 표시.</li>
     * </ul>
     */
    public int cleanup(int keep) {
        var pointer = serving.queryForList("SELECT version, previous_version FROM active_model_version WHERE id = 1");
        Set<String> protect = new HashSet<>();
        if (!pointer.isEmpty()) {
            protect.add((String) pointer.get(0).get("version"));
            Object prev = pointer.get(0).get("previous_version");
            if (prev != null) protect.add((String) prev);
        }
        int purged = 0;
        // STAGED 로 남은 버전 = 이전 publish 가 적재 도중 죽은 고아 (정상 흐름에서는 cleanup 시점에 STAGED 가 없다.
        // Airflow max_active_runs=1 로 publish 가 겹치지 않는다는 전제). FAILED 로 바꿔 아래에서 같이 지운다.
        int orphans = serving.update("UPDATE model_version SET status = 'FAILED', note = '적재 중단된 고아 버전 (cleanup)' "
                + "WHERE status = 'STAGED'");
        if (orphans > 0) log.warn("  STAGED 고아 버전 {}개를 FAILED 로 정리", orphans);
        for (String v : serving.queryForList("SELECT version FROM model_version WHERE status = 'FAILED'", String.class)) {
            int rows = deleteRows(v);
            modelFiles.delete(v);
            if (rows > 0) purged++;
        }
        List<String> healthy = serving.queryForList(
                "SELECT version FROM model_version WHERE status IN ('ACTIVE', 'RETIRED') ORDER BY created_at DESC, version DESC", String.class);
        for (int i = 0; i < healthy.size(); i++) {
            String v = healthy.get(i);
            if (i < keep || protect.contains(v)) continue;
            deleteRows(v);
            modelFiles.delete(v);
            serving.update("UPDATE model_version SET status = 'PURGED' WHERE version = ?", v);
            purged++;
        }
        return purged;
    }

    private int deleteRows(String version) {
        int n = 0;
        for (String t : VERSIONED_TABLES) n += serving.update("DELETE FROM " + t + " WHERE model_version = ?", version);
        return n;
    }
}
