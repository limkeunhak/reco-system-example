-- ═══════════════════════════════════════════════════════════════
-- 서빙 DB 스키마 (MySQL 8 / H2 MODE=MySQL 공통)
-- pipeline(publish) 과 recommend-api 가 같이 쓴다. 두 모듈 모두 빌드 시 classpath:db/serving-schema.sql 로 복사된다.
--
-- 핵심 설계: 추천 결과 테이블은 모두 model_version 컬럼을 가진다.
--   새 버전을 "옆에" 다 적재한 뒤 active_model_version 한 행만 바꾸면 전환 끝 (블루/그린).
--   API 는 요청마다 "현재 활성 버전" 의 행만 읽으므로 적재 중인 반쪽짜리 데이터를 볼 일이 없다.
--   롤백도 포인터를 이전 버전으로 돌리면 된다.
-- ═══════════════════════════════════════════════════════════════

-- 상품 마스터 (실무에선 게임/상점 DB 가 원본이고, 추천 쪽은 복제본이나 API 를 쓴다)
CREATE TABLE IF NOT EXISTS item (
    item_id     BIGINT       NOT NULL PRIMARY KEY,
    name        VARCHAR(200) NOT NULL,
    category    VARCHAR(40)  NOT NULL,
    price       INT          NOT NULL,
    on_sale     BOOLEAN      NOT NULL,
    one_time    BOOLEAN      NOT NULL,
    updated_at  DATETIME     NOT NULL
);

-- 유저가 이미 보유한 1회성 상품. 배치(publish) 가 채우고, API 가 구매 이벤트를 받으면 즉시 추가한다.
CREATE TABLE IF NOT EXISTS user_owned_item (
    user_id     BIGINT   NOT NULL,
    item_id     BIGINT   NOT NULL,
    acquired_at DATETIME NOT NULL,
    PRIMARY KEY (user_id, item_id)
);

-- 모델 버전 이력 (STAGED → ACTIVE → RETIRED, 또는 FAILED)
CREATE TABLE IF NOT EXISTS model_version (
    version       VARCHAR(40)   NOT NULL PRIMARY KEY,
    status        VARCHAR(16)   NOT NULL,
    created_at    DATETIME      NOT NULL,
    activated_at  DATETIME,
    metrics_json  VARCHAR(4000),
    note          VARCHAR(1000)
);

-- 현재 서빙 중인 버전을 가리키는 포인터. 항상 id = 1 인 한 행만 존재한다.
CREATE TABLE IF NOT EXISTS active_model_version (
    id               INT         NOT NULL PRIMARY KEY,
    version          VARCHAR(40) NOT NULL,
    previous_version VARCHAR(40),
    switched_at      DATETIME    NOT NULL
);

-- 인기 상품 (cold-start / fallback 용)
CREATE TABLE IF NOT EXISTS rec_popular_item (
    model_version VARCHAR(40) NOT NULL,
    rank_no       INT         NOT NULL,
    item_id       BIGINT      NOT NULL,
    score         DOUBLE      NOT NULL,
    PRIMARY KEY (model_version, rank_no)
);

-- 연관 상품 (Item-CF 유사도)
CREATE TABLE IF NOT EXISTS rec_item_similarity (
    model_version   VARCHAR(40) NOT NULL,
    item_id         BIGINT      NOT NULL,
    rank_no         INT         NOT NULL,
    similar_item_id BIGINT      NOT NULL,
    score           DOUBLE      NOT NULL,
    PRIMARY KEY (model_version, item_id, rank_no)
);

-- 유저별 추천 후보 (알고리즘별). PK 순서 = 조회 패턴(version, algorithm, user) 그대로라서 인덱스 한 번에 읽힌다.
CREATE TABLE IF NOT EXISTS rec_user_candidate (
    model_version VARCHAR(40) NOT NULL,
    algorithm     VARCHAR(20) NOT NULL,
    user_id       BIGINT      NOT NULL,
    rank_no       INT         NOT NULL,
    item_id       BIGINT      NOT NULL,
    score         DOUBLE      NOT NULL,
    PRIMARY KEY (model_version, algorithm, user_id, rank_no)
);

-- 유저 속성 (게임 내 상태). 캠페인 대상 조건(레벨, 결제 등급) 판단에 쓴다. pipeline publish 가 raw.users 에서 채운다.
-- 실무에선 게임 DB/유저 상태 서비스가 원본이고, 레벨처럼 자주 바뀌는 값은 실시간 피처(Redis)로 받기도 한다.
CREATE TABLE IF NOT EXISTS user_profile (
    user_id     BIGINT      NOT NULL PRIMARY KEY,
    level       INT         NOT NULL,
    pay_tier    VARCHAR(16) NOT NULL,
    signup_date DATE,
    updated_at  DATETIME    NOT NULL
);
