// 독립 Gradle 프로젝트: 루트 멀티모듈 빌드(settings.gradle.kts)에 포함되지 않는다.
// recommend-api 와는 "HTTP 계약"으로만 연결된다 → 코드/빌드 의존이 없어야 실제 게임 서버와 같은 관계가 된다.
rootProject.name = "sample-shop"
