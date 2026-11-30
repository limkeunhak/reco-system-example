-- ═══════════════════════════════════════════════════════════════
-- 운영 콘솔(admin-console) 스키마 (MySQL 8 / H2 MODE=MySQL 공통)
-- 원본 데이터는 admin-console 이 관리하고, recommend-api 는 admin-console 의
-- GET /internal/serving-config 를 주기적으로 읽어 반영한다 (DB 를 직접 읽지 않음 = 서비스 경계).
-- version 컬럼 = JPA 낙관적 락(@Version). 두 운영자가 같은 캠페인을 동시에 고치면 나중 저장이 409 로 실패한다.
-- ═══════════════════════════════════════════════════════════════

-- 추천 지면(슬롯): 상점 메인, 결제 직후, 이벤트 탭 ...
CREATE TABLE IF NOT EXISTS rec_slot (
    slot_id            VARCHAR(32)  NOT NULL PRIMARY KEY,
    display_name       VARCHAR(100) NOT NULL,
    default_size       INT          NOT NULL,
    max_per_category   INT          NOT NULL,
    allowed_categories VARCHAR(400) NOT NULL,          -- 콤마 구분, 빈 문자열 = 전체 허용
    strategy           VARCHAR(20)  NOT NULL,          -- EXPERIMENT(실험 배정 따름) | popularity | item_cf | bpr_mf
    rerank_enabled     BOOLEAN      NOT NULL,          -- model-server 실시간 재랭킹 사용 여부
    frequency_cap      INT          NOT NULL,          -- 같은 상품 하루 최대 노출 횟수 (0 = 제한 없음)
    enabled            BOOLEAN      NOT NULL,
    version            BIGINT       NOT NULL,
    updated_at         DATETIME     NOT NULL,
    updated_by         VARCHAR(64)  NOT NULL
);

-- 캠페인(운영 정책): 기간 + 대상 유저 조건 + 상품별 액션(PIN/BOOST/BLOCK)
CREATE TABLE IF NOT EXISTS campaign (
    campaign_id       BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name              VARCHAR(100) NOT NULL,
    slot_id           VARCHAR(32),                     -- NULL = 모든 슬롯
    start_at          DATETIME     NOT NULL,
    end_at            DATETIME     NOT NULL,
    enabled           BOOLEAN      NOT NULL,
    priority          INT          NOT NULL,           -- 같은 위치 PIN 충돌 시 높은 쪽이 이김
    target_min_level  INT,
    target_max_level  INT,
    target_pay_tiers  VARCHAR(100) NOT NULL,           -- 콤마 구분, 빈 문자열 = 전체
    version           BIGINT       NOT NULL,
    created_at        DATETIME     NOT NULL,
    updated_at        DATETIME     NOT NULL,
    updated_by        VARCHAR(64)  NOT NULL,
    INDEX idx_campaign_period (start_at, end_at)
);

CREATE TABLE IF NOT EXISTS campaign_item (
    id            BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    campaign_id   BIGINT      NOT NULL,
    item_id       BIGINT      NOT NULL,
    action        VARCHAR(10) NOT NULL,                -- PIN | BOOST | BLOCK
    pin_position  INT,                                 -- PIN: 1부터
    boost_factor  DOUBLE,                              -- BOOST: 점수 배수 (예: 1.5)
    CONSTRAINT fk_campaign_item FOREIGN KEY (campaign_id) REFERENCES campaign (campaign_id) ON DELETE CASCADE
);

-- A/B 실험. RUNNING 은 동시에 하나만.
CREATE TABLE IF NOT EXISTS experiment (
    experiment_id BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name          VARCHAR(64)  NOT NULL UNIQUE,
    salt          VARCHAR(64)  NOT NULL,
    status        VARCHAR(10)  NOT NULL,               -- DRAFT | RUNNING | STOPPED
    description   VARCHAR(500),
    started_at    DATETIME,
    ended_at      DATETIME,
    version       BIGINT       NOT NULL,
    created_at    DATETIME     NOT NULL,
    updated_at    DATETIME     NOT NULL,
    updated_by    VARCHAR(64)  NOT NULL
);

CREATE TABLE IF NOT EXISTS experiment_group (
    id              BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    experiment_id   BIGINT      NOT NULL,
    group_name      VARCHAR(32) NOT NULL,
    algorithm       VARCHAR(20) NOT NULL,
    traffic_percent INT         NOT NULL,
    sort_order      INT         NOT NULL,
    CONSTRAINT fk_experiment_group FOREIGN KEY (experiment_id) REFERENCES experiment (experiment_id) ON DELETE CASCADE
);

-- 변경 이력(감사 로그): 누가 언제 무엇을 바꿨나. 삭제/수정 없이 쌓기만 한다(append-only).
CREATE TABLE IF NOT EXISTS audit_log (
    audit_id     BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    actor        VARCHAR(64)   NOT NULL,
    action       VARCHAR(32)   NOT NULL,
    entity_type  VARCHAR(32)   NOT NULL,
    entity_id    VARCHAR(64)   NOT NULL,
    detail       VARCHAR(4000),
    created_at   DATETIME      NOT NULL,
    INDEX idx_audit_entity (entity_type, entity_id),
    INDEX idx_audit_created (created_at)
);

-- 동시성 제어용 잠금 행 (예: 실험 시작은 이 행을 FOR UPDATE 로 잡고 한 번에 하나씩). 행 자체에는 의미 있는 데이터가 없다.
CREATE TABLE IF NOT EXISTS admin_lock (
    lock_name VARCHAR(64) NOT NULL PRIMARY KEY
);
