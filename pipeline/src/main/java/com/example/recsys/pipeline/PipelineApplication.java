package com.example.recsys.pipeline;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * 배치 파이프라인 진입점. 웹 서버 없이 실행되고, 인자로 받은 단계만 수행한 뒤 종료한다.
 *
 * <pre>
 *   ./gradlew :pipeline:bootRun --args='all'          # 전체 (generate → ingest → transform → train → evaluate → publish)
 *   ./gradlew :pipeline:bootRun --args='train evaluate'
 *   ./gradlew :pipeline:bootRun --args='rollback'     # 직전 버전으로 되돌리기
 * </pre>
 *
 * 실무에서는 Airflow 같은 스케줄러가 각 단계를 별도 태스크로 호출하고, 실패 시 재시도/알림을 한다.
 * 그래서 단계별 개별 실행과 "실패하면 0 이 아닌 종료 코드" 를 지원하는 게 중요하다.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class PipelineApplication {
    public static void main(String[] args) {
        System.exit(SpringApplication.exit(SpringApplication.run(PipelineApplication.class, args)));
    }
}
