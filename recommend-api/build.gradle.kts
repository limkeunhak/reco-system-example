dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("com.github.ben-manes.caffeine:caffeine")
    implementation("io.github.resilience4j:resilience4j-spring-boot3:2.3.0")
    // Redis: 실시간 피처(최근 행동), 2계층 캐시(L2), 노출 빈도 제한
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    // 로컬 실행/테스트용 내장 Redis (redis-server 바이너리를 jar 에 담고 있다. 운영에서는 쓰지 않는다)
    implementation("com.github.codemonstur:embedded-redis:1.4.3")
    runtimeOnly("com.h2database:h2")
    runtimeOnly("com.mysql:mysql-connector-j")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
