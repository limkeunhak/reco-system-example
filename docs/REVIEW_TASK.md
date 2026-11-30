# 리뷰 요청서 (Gemini 리뷰어용)

## 대상
이 저장소 전체. 게임 상품 추천 시스템을 배우기 위한 학습용 샘플 프로젝트다.
- 명세: `docs/TASK.md` (1단계), `docs/TASK_PHASE2.md` (2단계: 실무형 스택으로 확장)
- 개발자 보고서: `docs/DEV_REPORT.md`
- 모듈: `pipeline` (배치 파이프라인·학습·평가·배포), `recommend-api` (Spring Boot 추천 API),
  `admin-console` (Kotlin 운영 콘솔 백엔드, JPA+MyBatis), `model-server` (Python FastAPI 모델 서빙), `airflow/`, `ops/grafana/`

## 배경
이 프로젝트를 읽을 사람은 추천 시스템을 처음 배우는 Java/Spring 백엔드 개발자다.
그래서 "돌아가는가"뿐 아니라 "배우는 사람에게 틀린 개념을 심어주지 않는가"도 중요하다.

## 파일 수정 금지
**파일을 수정·생성·삭제하지 말고 읽기만 한다.** 빌드나 테스트 실행(`./gradlew build`, model-server의 pytest)은 해도 된다.
JDK는 `~/.local/jdk` 아래에 설치돼 있다 (`JAVA_HOME` 설정이 필요할 수 있음).

## 리뷰 관점 (중요도 순)
1. **정확성 버그**: 잘못된 로직, 예외 처리 누락, 동시성 문제(캐시 무효화·버전 전환), SQL 오류
2. **추천 개념의 정확성**
   - train/test 분할에 데이터 누수가 없는가 (시간 기준 분할, 미래 정보가 피처에 섞이지 않는가)
   - Precision@K, Recall@K, NDCG@K, Coverage 계산식이 맞는가
   - Item CF 유사도 계산이 맞는가, 자기 자신·이미 산 상품을 추천하지 않는가
   - A/B 버킷팅이 유저별로 일관되고 고르게 나뉘는가
3. **서빙 안정성**: 타임아웃·서킷브레이커·fallback이 실제로 동작하는 구조인가, 모델 버전 전환이 원자적인가,
   model-server 장애 시 recommend-api가 버티는가, 운영 콘솔 설정 변경이 안전하게 반영되는가(동시 수정, 캐시 갱신)
4. **명세 누락**: `docs/TASK.md`, `docs/TASK_PHASE2.md` 항목 중 빠지거나 흉내만 낸 것
5. **학습 자료 품질**: `README.md`, `docs/LEARNING.md`, `docs/EXERCISES.md`, `docs/ARCHITECTURE.md` 설명이 코드와 맞는가, 틀린 설명이 있는가
6. 테스트가 핵심 로직을 실제로 검증하는가
7. Kotlin 코드가 Kotlin답게 작성됐는가(null 안정성, data class, JPA와 Kotlin 조합의 함정), JPA와 MyBatis 사용 구분이 합리적인가

스타일·취향 문제는 마지막에 짧게만.

## 결과 형식
마지막에 한국어 마크다운으로 화면에 출력한다. 각 항목:

```
### [심각도: 높음|중간|낮음] 제목
- 위치: 파일경로:줄번호
- 문제: 무엇이 잘못됐는지
- 근거: 왜 문제인지 (재현 방법이나 구체적 입력)
- 제안: 어떻게 고치면 되는지
```

심각도 높은 것부터. 확실하지 않은 건 "추정"이라고 표시한다. 마지막에 전체 총평 3~5줄.
