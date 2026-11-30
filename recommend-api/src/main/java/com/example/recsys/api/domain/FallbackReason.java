package com.example.recsys.api.domain;

/**
 * 개인화 결과 대신(또는 보충으로) 인기도를 쓴 이유. 응답·로그·메트릭에 남겨서
 * "fallback 비율이 왜 올랐나" 를 원인별로 볼 수 있게 한다.
 */
public enum FallbackReason {
    /** 활성 모델 버전이 아직 없음 (파이프라인 미실행) */
    NO_ACTIVE_MODEL,
    /** 개인화 후보가 없음 = cold-start 유저 / 연관 상품 없음 */
    NO_CANDIDATES,
    /** 필터 후 후보가 size 보다 적어 인기도로 채움 */
    INSUFFICIENT_CANDIDATES,
    /** 서킷브레이커 OPEN: DB 를 부르지 않고 바로 fallback */
    CIRCUIT_OPEN,
    /** DB 오류/타임아웃 */
    DB_ERROR,
    /** 운영 콘솔에서 슬롯을 꺼 둠 → 빈 목록 (게임 클라이언트는 영역을 숨긴다) */
    SLOT_DISABLED
}
