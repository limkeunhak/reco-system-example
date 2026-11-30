package com.example.recsys.pipeline;

import com.example.recsys.pipeline.stage.Stage;
import com.example.recsys.pipeline.stage.StageFailedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 인자로 받은 단계 이름을 순서대로 실행하고, 단계별 소요 시간과 결과 요약을 로그로 남긴다. */
@Component
public class PipelineRunner implements ApplicationRunner, ExitCodeGenerator {

    private static final Logger log = LoggerFactory.getLogger(PipelineRunner.class);
    /** 'all' 이 실행하는 순서. rollback 은 운영용이라 all 에 포함하지 않는다. */
    private static final List<String> ALL = List.of("generate", "ingest", "transform", "train", "evaluate", "publish");

    private final Map<String, Stage> stages = new LinkedHashMap<>();
    private int exitCode = 0;

    public PipelineRunner(List<Stage> stageBeans) {
        stageBeans.forEach(s -> stages.put(s.name(), s));
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> requested = new ArrayList<>();
        for (String a : args.getNonOptionArgs()) {
            if (a.equals("all")) requested.addAll(ALL); else requested.add(a);
        }
        if (requested.isEmpty()) {
            log.info("사용법: bootRun --args='<단계...>'  단계 = all | {}", String.join(" | ", stages.keySet()));
            return;
        }
        for (String name : requested) {
            if (!stages.containsKey(name)) {
                log.error("알 수 없는 단계: {} (가능: all, {})", name, stages.keySet());
                exitCode = 1;
                return;
            }
        }

        long total = System.nanoTime();
        for (String name : requested) {
            long t0 = System.nanoTime();
            log.info("▶ [{}] 시작", name);
            try {
                String summary = stages.get(name).run();
                log.info("✔ [{}] 완료 ({} ms) {}", name, (System.nanoTime() - t0) / 1_000_000, summary);
            } catch (StageFailedException e) {
                // 검증 실패 같은 "예상된 실패". 스케줄러가 알 수 있게 종료 코드를 다르게 준다.
                log.error("✘ [{}] 실패: {}", name, e.getMessage());
                exitCode = e.exitCode();
                return;
            } catch (Exception e) {
                log.error("✘ [{}] 오류", name, e);
                exitCode = 1;
                return;
            }
        }
        log.info("■ 파이프라인 종료: {} 단계, 총 {} ms", requested.size(), (System.nanoTime() - total) / 1_000_000);
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }
}
