package com.example.recsys.api.repository;

import com.example.recsys.api.config.RecsysProperties;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Component;

import java.util.concurrent.ThreadLocalRandom;

/**
 * 장애 주입 (실습용). /admin/chaos 로 켜면 추천 경로의 DB 조회가 일정 확률로 실패하거나 느려진다.
 * 서킷브레이커가 열리고 fallback 으로 넘어가는 과정을 curl 로 직접 볼 수 있다.
 * 넷플릭스의 Chaos Monkey 에서 이름을 따왔다. 운영 설정에서는 recsys.chaos.enabled=false.
 */
@Component
public class ChaosMonkey {

    private final boolean enabled;
    private volatile double failureRate = 0;
    private volatile long latencyMs = 0;

    public ChaosMonkey(RecsysProperties props) {
        this.enabled = props.chaos() != null && props.chaos().enabled();
    }

    public boolean enabled() {
        return enabled;
    }

    public void configure(double failureRate, long latencyMs) {
        if (!enabled) throw new IllegalStateException("chaos 비활성화됨");
        this.failureRate = Math.max(0, Math.min(1, failureRate));
        this.latencyMs = Math.max(0, Math.min(5000, latencyMs));
    }

    public double failureRate() {
        return failureRate;
    }

    public long latencyMs() {
        return latencyMs;
    }

    void maybeInject() {
        if (!enabled) return;
        if (latencyMs > 0) {
            try {
                Thread.sleep(latencyMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (failureRate > 0 && ThreadLocalRandom.current().nextDouble() < failureRate) {
            throw new DataAccessResourceFailureException("chaos: 주입된 DB 장애");
        }
    }
}
