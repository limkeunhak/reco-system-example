# 작업 명세: 추천 API를 쓰는 샘플 게임 상점 서비스

## 배경
이 저장소는 게임 상품 추천 시스템 학습용 프로젝트다(`docs/TASK.md`, `README.md` 참고).
`recommend-api`(포트 8080)가 추천을 제공한다. 지금은 curl로만 확인할 수 있어서, **추천을 실제로 소비하는 쪽**을 만든다.
실무에서 추천 API를 부르는 쪽은 게임 서버(또는 웹샵 서버)이고, 클라이언트는 그 서버를 통해 상점 화면을 그린다.
학습자가 "추천 응답이 화면에 어떻게 쓰이고, 노출·클릭·구매 이벤트가 어떻게 다시 추천 시스템으로 돌아가는지"를 눈으로 보게 하는 게 목적이다.

## 동시 작업 주의 (중요)
- 다른 에이전트가 같은 저장소에서 2단계(admin-console, model-server 등)를 개발 중이다.
- **`sample-shop/` 폴더 안에서만 파일을 만들고 수정한다.** 루트의 `settings.gradle.kts`, `build.gradle.kts`, 다른 모듈, `docs/`는 수정하지 않는다(이 명세 파일 포함).
- `sample-shop/`은 루트 Gradle 빌드에 포함하지 않는 **독립 Gradle 프로젝트**로 만든다(자체 `settings.gradle.kts`, Gradle Wrapper).
- 루트에서 `./gradlew` 를 실행하지 않는다(상대 에이전트 빌드와 충돌). recommend-api를 직접 띄우지 않는다.
- recommend-api의 API 계약은 `recommend-api/src/main/java/.../web/` 의 컨트롤러와 `web/dto/` 를 **읽어서** 맞춘다.
  2단계에서 필드가 늘어날 수 있으니 알 수 없는 필드는 무시하게(`FAIL_ON_UNKNOWN_PROPERTIES=false`) 한다.
- JDK 21은 `~/.local/jdk` 에 있다.

## 만들 것: `sample-shop` (Spring Boot 3.5, Java 21, 포트 8090)
게임 서버(BFF) + 간단한 웹 상점 화면. 프론트는 빌드 도구 없이 정적 HTML/CSS/바닐라 JS(또는 Thymeleaf)로 충분하다.

### 화면
1. **유저 선택**: 몇 명의 샘플 유저(레벨·결제 등급 다름) + "신규 유저"(cold start) 선택. 로그인 흉내.
2. **상점 메인**: `slot=shop_main` 추천 상품 카드(이름, 카테고리, 가격). 소모품 상점 탭은 `slot=consumable_shop`.
3. **상품 상세**: 구매 버튼, 연관 상품(`/v1/items/{id}/similar`).
4. **구매**: 구매하면 재화 차감·보유 목록 추가(게임 서버의 유저 상태), 다시 메인에 오면 1회성 상품이 빠지는 것 확인.
5. **디버그 패널(토글)**: 응답의 modelVersion, 실험군, fallback 여부·이유, 아이템별 source/score, 추천 API 응답 시간.
   학습용이므로 기본으로 켜 둔다.
6. **A/B 결과 화면**: 샘플 상점이 보낸 이벤트로 실험군별 노출 수, 클릭 수, 구매 수, CTR, CVR 표.

### 게임 서버(BFF) 역할
- 클라이언트는 recommend-api를 직접 부르지 않고 sample-shop 서버를 거친다. 이유(인증, 유저 상태 결합, 장애 격리)를 주석으로 설명.
- recommend-api 호출: 짧은 타임아웃(예: 300ms). **recommend-api가 꺼져 있어도 상점 화면은 떠야 한다** →
  게임 서버 측 기본 진열(고정 상품 목록)로 대체하고 화면에 "추천 서버 응답 없음" 표시. 추천 서버 내부 fallback과 구분되는 2차 방어선임을 문서화.
- **이벤트 추적**: 카드가 화면에 보이면 impression, 누르면 click, 사면 purchase를 `POST /v1/events`로 전송.
  추천 응답의 requestId, 실험군, 모델 버전, 슬롯, 노출 위치(position)를 함께 보낸다(EventRequest DTO가 받는 필드에 맞춰서).
  impression은 모아서 보내기(배치)와 중복 노출 방지 정도를 고려. 전송 실패가 화면 동작을 막지 않게 비동기로.
- 이벤트는 A/B 결과 화면을 위해 sample-shop 쪽에도 기록(메모리 또는 로컬 파일).

### 트래픽 시뮬레이터
- 버튼 또는 엔드포인트로 가상 유저 N명이 상점을 둘러보고 클릭·구매하는 행동을 재생한다.
  유저마다 선호 카테고리를 두어, 추천이 선호와 맞으면 클릭 확률이 올라가게 한다.
- 이걸 돌린 뒤 A/B 결과 화면에서 실험군 간 CTR 차이를 보고, 쌓인 이벤트가 다음 파이프라인 학습에 들어가는 피드백 루프를 체험할 수 있게 한다.

### 테스트와 검증
- recommend-api는 스텁으로 대체해 테스트한다(MockWebServer, WireMock, 또는 MockRestServiceServer).
  정상 응답, 타임아웃, 5xx, 연결 거부 각각에서 화면용 응답이 어떻게 나오는지.
- 이벤트 전송 로직, CTR/CVR 계산 단위 테스트.
- `cd sample-shop && ./gradlew build` 통과.
- recommend-api 없이 sample-shop을 띄워 fallback 화면이 뜨는 것까지 직접 확인한다.
  실제 recommend-api와의 연동 확인은 메인 세션이 나중에 한다.

### 문서
- `sample-shop/README.md` (한국어): 실행 방법, 화면 설명, 요청 흐름(클라이언트 → 게임 서버 → recommend-api),
  이벤트 설계(왜 requestId·position이 필요한지), 2차 fallback, 시뮬레이터로 해볼 실습 3~4개.
- 마지막에 "검증 결과" 섹션: 테스트 결과, 확인한 것, 알려진 한계.
