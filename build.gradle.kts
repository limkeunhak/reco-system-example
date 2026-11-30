plugins {
    java
    id("org.springframework.boot") version "3.5.16" apply false
    id("io.spring.dependency-management") version "1.1.7" apply false
    // admin-console(Kotlin) 용. apply false: 플러그인 버전만 여기서 고정하고 실제 적용은 모듈에서 한다.
    kotlin("jvm") version "2.3.21" apply false
    kotlin("plugin.spring") version "2.3.21" apply false
    kotlin("plugin.jpa") version "2.3.21" apply false
}

allprojects {
    group = "com.example.recsys"
    version = "0.1.0"
    repositories { mavenCentral() }
}

subprojects {
    apply(plugin = "java")
    apply(plugin = "org.springframework.boot")
    apply(plugin = "io.spring.dependency-management")

    java {
        toolchain { languageVersion.set(JavaLanguageVersion.of(21)) }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.compilerArgs.add("-parameters")
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        // 테스트도 루트 기준 경로(./data ...)를 쓰지 않도록 각 테스트가 임시 디렉터리를 지정한다.
        testLogging { events("passed", "skipped", "failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    }

    // bootRun 은 기본적으로 모듈 디렉터리에서 실행된다.
    // 두 앱이 같은 ./data 디렉터리(원천 로그, DuckDB, H2 서빙 DB)를 공유하도록 작업 디렉터리를 루트로 맞춘다.
    tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootRun") {
        workingDir = rootProject.projectDir
    }
}

// 서빙 DB 스키마는 루트 db/ 에 하나만 두고 두 모듈 classpath(db/serving-schema.sql)로 복사한다.
subprojects {
    tasks.named<ProcessResources>("processResources") {
        from(rootProject.file("db")) { into("db") }
    }
}
