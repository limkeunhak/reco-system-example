package com.example.recsys.admin

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

/**
 * 추천 운영 콘솔 백엔드.
 *
 * 게임팀 운영자가 "운영 목적"을 추천에 반영하는 곳이다: 슬롯별 전략, 기간 한정 캠페인(고정 노출/부스팅/제외),
 * A/B 실험, 모델 버전 전환·롤백. 변경은 모두 감사 로그로 남는다.
 * recommend-api 는 GET /internal/serving-config 를 주기적으로 읽어 재시작 없이 반영한다.
 *
 * JPA vs MyBatis 사용 기준 (이 모듈의 핵심 학습 포인트):
 *  - JPA: 이 서비스가 "소유" 하는 엔티티의 생성/수정/삭제, 연관관계(캠페인 ↔ 캠페인 상품), 낙관적 락(@Version)
 *  - MyBatis: 동적 조건 검색 + 페이지네이션, 집계/통계, 다른 시스템(pipeline)이 소유한 테이블 조회처럼 SQL 이 주인공인 곳
 */
@SpringBootApplication
class AdminConsoleApplication

fun main(args: Array<String>) {
    runApplication<AdminConsoleApplication>(*args)
}
