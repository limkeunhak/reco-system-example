package com.example.recsys.api.config;

import com.example.recsys.api.config.ServingConfig.Campaign;
import com.example.recsys.api.config.ServingConfig.Slot;
import com.example.recsys.api.experiment.ExperimentAssigner;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 운영 설정(슬롯, 캠페인, 실험)을 admin-console 에서 몇 초마다 가져와 메모리에 들고 있는다.
 *
 * <ul>
 *   <li>ETag: 바뀐 게 없으면 304 → 본문 없이 끝 (폴링 비용 최소)</li>
 *   <li>새 설정은 검증(실험 버킷 구간) 후 AtomicReference 로 한 번에 교체 → 요청 처리 중 반쯤 바뀐 설정을 보지 않음</li>
 *   <li>admin-console 이 죽으면 마지막으로 받은 설정을 계속 쓴다 (last-known-good). 한 번도 못 받았으면 application.yml 기본값</li>
 * </ul>
 * 운영 콘솔 장애가 추천 장애로 번지지 않게 하는 것이 핵심이다. (설정 변경만 잠시 늦어질 뿐)
 */
@Component
public class ServingConfigHolder {

    private static final Logger log = LoggerFactory.getLogger(ServingConfigHolder.class);

    /** 요청 처리에 쓰는 "현재 유효한 설정" 한 묶음 */
    public record Effective(String source, String configVersion, Instant loadedAt, Map<String, Slot> slots,
                            List<Campaign> campaigns, ExperimentAssigner assigner) {
        public Slot slot(String slotId) {
            return slots.get(slotId);
        }
    }

    private final RecsysProperties.AdminConsole cfg;
    private final Effective defaults;
    private final AtomicReference<Effective> current = new AtomicReference<>();
    private final RestClient client;
    private final MeterRegistry meters;
    private volatile String etag;
    private volatile boolean lastFailed = false;

    public ServingConfigHolder(RecsysProperties props, RestClient.Builder builder, MeterRegistry meters) {
        this.cfg = props.adminConsole();
        this.meters = meters;
        this.defaults = buildDefaults(props);
        this.current.set(defaults);
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(cfg == null ? 1000 : cfg.timeoutMs())).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMillis(cfg == null ? 1000 : cfg.timeoutMs()));
        this.client = builder.clone().requestFactory(factory).baseUrl(cfg == null || cfg.baseUrl() == null ? "http://localhost" : cfg.baseUrl()).build();
    }

    public Effective current() {
        return current.get();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        refresh();
    }

    @Scheduled(fixedDelayString = "${recsys.admin-console.refresh-interval-ms:5000}",
            initialDelayString = "${recsys.admin-console.refresh-interval-ms:5000}")
    public void scheduled() {
        refresh();
    }

    /** @return 설정이 바뀌었으면 true */
    public synchronized boolean refresh() {
        if (cfg == null || !cfg.enabled()) return false;
        try {
            Result r = client.get().uri("/internal/serving-config")
                    .headers(h -> { if (etag != null) h.set(HttpHeaders.IF_NONE_MATCH, etag); })
                    .exchange((req, res) -> {
                        if (res.getStatusCode().value() == 304) return new Result(null, null);
                        if (!res.getStatusCode().is2xxSuccessful()) throw new IllegalStateException("HTTP " + res.getStatusCode().value());
                        return new Result(res.bodyTo(ServingConfig.Document.class), res.getHeaders().getETag());
                    });
            if (lastFailed) log.info("admin-console 연결 복구");
            lastFailed = false;
            if (r.doc == null) {
                meters.counter("recsys.serving_config.refresh", "result", "not_modified").increment();
                return false;
            }
            Effective next = fromDocument(r.doc); // 실험 구간이 잘못됐으면 여기서 예외 → 기존 설정 유지
            current.set(next);
            etag = r.etag;
            meters.counter("recsys.serving_config.refresh", "result", "updated").increment();
            log.atInfo().addKeyValue("event", "serving_config_updated").addKeyValue("configVersion", next.configVersion())
                    .log("운영 설정 반영: version={} 슬롯 {}개, 캠페인 {}개", next.configVersion(), next.slots().size(), next.campaigns().size());
            return true;
        } catch (Exception e) {
            meters.counter("recsys.serving_config.refresh", "result", "error").increment();
            // 장애가 계속되는 동안 5초마다 같은 경고가 쌓이지 않게 상태가 바뀔 때만 WARN
            if (!lastFailed) log.warn("admin-console 설정 갱신 실패 → 마지막 설정 유지 (source={}, version={}): {}",
                    current.get().source(), current.get().configVersion(), e.toString());
            lastFailed = true;
            return false;
        }
    }

    public boolean lastRefreshFailed() {
        return lastFailed;
    }

    private record Result(ServingConfig.Document doc, String etag) {}

    private Effective fromDocument(ServingConfig.Document d) {
        Map<String, Slot> slots = new LinkedHashMap<>();
        if (d.slots() != null) d.slots().forEach(s -> slots.put(s.slotId(), s));
        // 운영 중인 실험이 없으면 application.yml 의 기본 실험을 쓴다 (슬롯이 EXPERIMENT 전략일 때 알고리즘을 정해야 하므로)
        ExperimentAssigner assigner = d.experiment() == null ? defaults.assigner()
                : new ExperimentAssigner(new RecsysProperties.Experiment(d.experiment().name(), d.experiment().salt(),
                d.experiment().groups().stream()
                        .map(g -> new RecsysProperties.Experiment.Group(g.name(), g.algorithm(), g.bucketFrom(), g.bucketTo())).toList()));
        return new Effective("admin-console", d.configVersion(), Instant.now(), Map.copyOf(slots),
                d.campaigns() == null ? List.of() : List.copyOf(d.campaigns()), assigner);
    }

    private static Effective buildDefaults(RecsysProperties props) {
        Map<String, Slot> slots = new LinkedHashMap<>();
        props.slots().forEach((id, p) -> slots.put(id, new Slot(id, id, 10, p.maxPerCategory(),
                p.allowedCategories() == null ? List.of() : p.allowedCategories(), ServingConfig.STRATEGY_EXPERIMENT, false, 0, true)));
        return new Effective("defaults", "application.yml", Instant.now(), Map.copyOf(slots), List.of(),
                new ExperimentAssigner(props.experiment()));
    }
}
