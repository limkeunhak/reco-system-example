# 작업 명세 3단계: 리뷰 반영 + 샘플 상점 연동

## 1. 1단계 리뷰 반영
`docs/REVIEW_PHASE1.md`의 항목을 현재 코드(2단계 반영 후) 기준으로 확인하고 고친다.
"반드시 고칠 것" 1~4번과 "문서 정정"은 필수, "고치면 좋은 것" 5~10번도 가능한 한 반영한다.
이미 2단계에서 해결된 항목은 그렇다고 적는다. 고친 항목마다 회귀 테스트를 붙인다.

## 2. 샘플 상점(`sample-shop/`) 연동
`sample-shop/`은 다른 에이전트가 만든 독립 Gradle 프로젝트다(게임 서버 역할 BFF + 웹 상점, `sample-shop/README.md` 참고).
- **포트 충돌**: sample-shop과 model-server가 둘 다 8090이다. model-server는 8090 유지, **sample-shop을 8070으로** 바꾸고 문서도 고친다.
- **이벤트 필드**: sample-shop은 이벤트에 `position`을 보내지만 recommend-api `EventRequest`에 없어 무시된다.
  `position`(그리고 필요하면 응답 아이템의 `source`, 예: campaign_pin)을 받도록 추가하고,
  requestId·experimentGroup·modelVersion·position·source가 **웨어하우스까지 적재**되게 ingest를 고친다(리뷰 "문서 정정" 항목과 연결).
- **상품 목록**: sample-shop이 빌드 시점 상품 스냅샷 대신 현재 상품 목록을 쓰도록 기본 동작을 정리한다
  (예: recommend-api 또는 `data/raw/items/items.csv`에서 읽기). 파이프라인으로 데이터를 새로 만들어도 이벤트가 400으로 거절되지 않게.
- 2단계 응답에 추가된 필드(`rerank`, `matchedCampaigns`, `configVersion`, 새 fallback 사유)를 sample-shop 디버그 패널에 보여준다.
  캠페인 PIN 상품은 카드에 표시한다.
- sample-shop의 신규 유저 이벤트가 다음 학습에 반영되는지(리뷰 4번)와 연결해서 확인한다.

## 3. 끝에서 끝까지 확인
`rm -rf data`부터 시작해서: pipeline all → model-server → admin-console → recommend-api → sample-shop(8070)
→ 시뮬레이터 실행 → A/B 결과 확인 → pipeline 재실행 → 새 버전이 재시작 없이 반영되고, 시뮬레이터 이벤트(신규 유저 포함)가 학습 데이터에 들어갔는지 확인.
명령과 핵심 출력을 `docs/DEV_REPORT.md`에 "3단계" 섹션으로 추가한다.

## 제약
- `docs/ARCHITECTURE.md`, `docs/architecture.html`, `docs/REVIEW_TASK.md`, `docs/REVIEW_PHASE1.md`는 수정하지 않는다.
- `./gradlew build`, `cd sample-shop && ./gradlew build`, `cd model-server && uv run pytest` 모두 통과해야 한다.
- git 커밋은 하지 않는다.
- 작업이 끝나면 띄운 서버(8070/8080/8081/8090)는 모두 종료한다.
