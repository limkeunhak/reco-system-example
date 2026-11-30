rootProject.name = "recommended-system-sample"

// 멀티모듈: 배치(pipeline)와 서빙(recommend-api)을 분리한다.
// 실무에서도 "학습/배치"와 "온라인 서빙"은 배포 주기와 장애 영향 범위가 달라서 보통 별도 애플리케이션으로 둔다.
// admin-console: 게임팀 운영자가 추천을 조정하는 백오피스 API (Kotlin + JPA + MyBatis)
include("pipeline", "recommend-api", "admin-console")
