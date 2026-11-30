package com.example.recsys.pipeline.stage;

import com.example.recsys.pipeline.support.ServingModelRegistry;
import org.springframework.stereotype.Component;

/**
 * 운영용: 활성 버전을 직전 버전으로 되돌린다. (새 모델 배포 후 온라인 지표가 나빠졌을 때)
 * ./gradlew :pipeline:bootRun --args='rollback'
 */
@Component
public class RollbackStage implements Stage {

    private final ServingModelRegistry registry;

    public RollbackStage(ServingModelRegistry registry) {
        this.registry = registry;
    }

    @Override
    public String name() {
        return "rollback";
    }

    @Override
    public String run() {
        String before = registry.activeVersion().orElse(null);
        String target = registry.rollback();
        return "활성 버전 " + before + " → " + target;
    }
}
