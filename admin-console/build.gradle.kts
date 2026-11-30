// 추천 운영 콘솔 백엔드 (Kotlin). 루트 build.gradle.kts 의 subprojects 설정(Java 21, Spring Boot)을 그대로 받는다.
plugins {
    kotlin("jvm")
    kotlin("plugin.spring") // @Component 등 스프링 빈 클래스를 자동 open (Kotlin 클래스는 기본 final 이라 프록시를 못 만든다)
    kotlin("plugin.jpa")    // @Entity 에 기본 생성자 자동 생성 (JPA 는 no-arg 생성자가 필요)
}

// Spring Boot 3.5 의 의존성 관리가 고정한 Kotlin 버전 대신 플러그인 버전(2.3.x)을 쓰도록 맞춘다.
extra["kotlin.version"] = "2.3.21"

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.mybatis.spring.boot:mybatis-spring-boot-starter:3.0.5")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("io.micrometer:micrometer-registry-prometheus")
    runtimeOnly("com.h2database:h2")
    runtimeOnly("com.mysql:mysql-connector-j")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-java-parameters")
    }
}

// @Entity 클래스를 open 으로 (지연 로딩 프록시용)
allOpen {
    annotation("jakarta.persistence.Entity")
    annotation("jakarta.persistence.MappedSuperclass")
    annotation("jakarta.persistence.Embeddable")
}
