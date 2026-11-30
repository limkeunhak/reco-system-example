dependencies {
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    // "데이터 웨어하우스" 역할 (Snowflake 대체). 파일 하나짜리 분석용 컬럼형 DB.
    implementation("org.duckdb:duckdb_jdbc:1.5.6.0")
    // 서빙 DB: 기본 H2(MySQL 모드), mysql 프로필에서는 MySQL
    runtimeOnly("com.h2database:h2")
    runtimeOnly("com.mysql:mysql-connector-j")
    implementation("com.fasterxml.jackson.core:jackson-databind")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootRun") {
    jvmArgs("-Xmx2g")
}
