package com.example.shop.sim;

import com.example.shop.catalog.Catalog;
import com.example.shop.config.ShopProperties;
import com.example.shop.event.EventTracker;
import com.example.shop.shop.ShopService;
import com.example.shop.shop.ShopViews.Card;
import com.example.shop.shop.ShopViews.ShopView;
import com.example.shop.user.GameUser;
import com.example.shop.user.UserService;
import com.example.shop.web.ShopException;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 트래픽 시뮬레이터: 가상 유저 N명이 상점을 둘러보고 클릭·구매한다.
 *
 * 실제 클라이언트와 "같은 경로" 를 탄다: ShopService.shop() → (recommend-api 호출, 2차 fallback) → EventTracker.
 * 그래서 시뮬레이션 이벤트도 recommend-api /v1/events 로 전달되어 다음 파이프라인 학습 입력이 된다 (피드백 루프).
 *
 * 행동 모델 (학습용 단순화):
 *   P(click) = base × 위치감쇠(position) × (선호 카테고리면 matchBoost)
 *   P(purchase | click) = 선호면 0.35, 아니면 0.10
 * → 추천이 유저 취향을 잘 맞히는 실험군일수록 CTR 이 올라간다.
 */
@Component
public class TrafficSimulator {

    private static final Logger log = LoggerFactory.getLogger(TrafficSimulator.class);

    static final double BASE_CLICK = 0.05;
    static final double MATCH_BOOST = 4.0;
    static final double BUY_IF_MATCH = 0.35;
    static final double BUY_OTHERWISE = 0.10;

    /** @param newUserShare 가상 유저 중 "학습 데이터에 없는 신규 유저" 비율 (0~1, 기본 0). 신규 유저 id 는 NEW_USER_BASE 부터 */
    public record Request(Integer users, Integer sessionsPerUser, Double consumableShare, Long seed, Double newUserShare) {
        public Request(Integer users, Integer sessionsPerUser, Double consumableShare, Long seed) {
            this(users, sessionsPerUser, consumableShare, seed, null);
        }
    }

    /** 시뮬레이터 신규 유저 id 시작값. 합성 데이터(1~2000)와 샘플 유저(990001 등)와 겹치지 않게 */
    public static final long NEW_USER_BASE = 980_000L;

    private final ShopService shop;
    private final UserService users;
    private final EventTracker tracker;
    private final Catalog catalog;
    private final ShopProperties.Simulator cfg;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "traffic-simulator");
        t.setDaemon(true);
        return t;
    });

    private volatile PreferenceModel prefs;
    private volatile long prefsStamp = Long.MIN_VALUE;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean stopRequested = new AtomicBoolean();
    private final AtomicLong sessions = new AtomicLong();
    private final AtomicLong impressions = new AtomicLong();
    private final AtomicLong clicks = new AtomicLong();
    private final AtomicLong purchases = new AtomicLong();
    private final AtomicLong bffFallbackSessions = new AtomicLong();
    private final AtomicLong newUsers = new AtomicLong();
    private volatile long plannedSessions;
    private volatile Instant startedAt;
    private volatile Instant finishedAt;
    private volatile String error;

    public TrafficSimulator(ShopService shop, UserService users, EventTracker tracker, Catalog catalog, ShopProperties props) {
        this.shop = shop;
        this.users = users;
        this.tracker = tracker;
        this.catalog = catalog;
        this.cfg = props.simulator();
    }

    /**
     * 선호 모델. 과거 로그 디렉터리가 바뀌면(파이프라인 generate 재실행) 다시 읽는다 (4단계 리뷰 #11: 예전엔 최초 1회만 로드).
     * 디렉터리 안 파일들의 최신 수정 시각으로 변경을 감지한다.
     */
    synchronized PreferenceModel prefs() {
        long stamp = historyStamp();
        if (prefs == null || stamp != prefsStamp) {
            prefs = PreferenceModel.load(cfg.historyDir(), catalog);
            prefsStamp = stamp;
        }
        return prefs;
    }

    private long historyStamp() {
        String dir = cfg.historyDir();
        if (dir == null || dir.isBlank() || !java.nio.file.Files.isDirectory(java.nio.file.Path.of(dir))) return -1;
        try (var s = java.nio.file.Files.list(java.nio.file.Path.of(dir))) {
            return s.mapToLong(p -> p.toFile().lastModified()).max().orElse(-1) ^ (long) dirCount(dir) << 40;
        } catch (java.io.IOException e) {
            return -1;
        }
    }

    private static int dirCount(String dir) {
        String[] names = new java.io.File(dir).list();
        return names == null ? 0 : names.length;
    }

    /** 비동기로 시작한다. 이미 돌고 있으면 409. */
    public Map<String, Object> start(Request req) {
        int n = clamp(req.users() == null ? 200 : req.users(), 1, 5000);
        int perUser = clamp(req.sessionsPerUser() == null ? 3 : req.sessionsPerUser(), 1, 20);
        double consumable = req.consumableShare() == null ? 0.2 : Math.max(0, Math.min(1, req.consumableShare()));
        long seed = req.seed() == null ? System.nanoTime() : req.seed();
        double newShare = req.newUserShare() == null ? 0 : Math.max(0, Math.min(1, req.newUserShare()));
        if (!running.compareAndSet(false, true)) throw ShopException.conflict("SIMULATION_RUNNING", "시뮬레이션이 이미 실행 중입니다");
        resetCounters(n * (long) perUser);
        executor.submit(() -> {
            try {
                run(n, perUser, consumable, seed, newShare);
            } catch (Exception e) {
                error = e.toString();
                log.warn("시뮬레이션 실패", e);
            } finally {
                finishedAt = Instant.now();
                running.set(false);
            }
        });
        return Map.of("started", true, "users", n, "sessionsPerUser", perUser, "seed", seed, "newUserShare", newShare);
    }

    /** 테스트·엔드포인트용 동기 실행 */
    public Map<String, Object> runSync(int n, int perUser, double consumableShare, long seed) {
        return runSync(n, perUser, consumableShare, seed, 0);
    }

    public Map<String, Object> runSync(int n, int perUser, double consumableShare, long seed, double newUserShare) {
        if (!running.compareAndSet(false, true)) throw ShopException.conflict("SIMULATION_RUNNING", "시뮬레이션이 이미 실행 중입니다");
        try {
            resetCounters(n * (long) perUser);
            run(n, perUser, consumableShare, seed, newUserShare);
        } finally {
            finishedAt = Instant.now();
            running.set(false);
        }
        return status();
    }

    public void stop() {
        stopRequested.set(true);
    }

    private void resetCounters(long planned) {
        stopRequested.set(false);
        sessions.set(0);
        impressions.set(0);
        clicks.set(0);
        purchases.set(0);
        bffFallbackSessions.set(0);
        newUsers.set(0);
        plannedSessions = planned;
        startedAt = Instant.now();
        finishedAt = null;
        error = null;
    }

    private void run(int n, int perUser, double consumableShare, long seed, double newUserShare) {
        Random rnd = new Random(seed);
        PreferenceModel pm = prefs();
        int maxUser = Math.max(10, cfg.maxUsers());
        for (int u = 0; u < n && !stopRequested.get(); u++) {
            long userId;
            if (rnd.nextDouble() < newUserShare) {
                // 신규 유저: 학습 데이터에 없다 → 처음엔 cold start(NO_CANDIDATES). 이 유저의 클릭/구매가 다음 배치에서 개인화되는지 보는 용도
                userId = NEW_USER_BASE + u;
                newUsers.incrementAndGet();
            } else {
                do {
                    userId = 1 + rnd.nextInt(maxUser); // 합성 데이터에 있는 유저 → 개인화 후보가 있다
                } while (users.isSampleUser(userId));
            }
            GameUser user = users.virtual(userId);
            List<String> liked = pm.preferred(userId);
            for (int s = 0; s < perUser && !stopRequested.get(); s++) {
                String slot = rnd.nextDouble() < consumableShare ? "consumable_shop" : "shop_main";
                session(rnd, user, liked, slot);
            }
        }
    }

    private void session(Random rnd, GameUser user, List<String> liked, String slot) {
        ShopView view = shop.shop(user, slot);
        sessions.incrementAndGet();
        if (view.meta().bffFallback()) bffFallbackSessions.incrementAndGet();
        String rid = view.meta().requestId();
        for (Card c : view.cards()) {
            if (tracker.track(user.userId(), new EventTracker.Input("impression", c.itemId(), rid, slot, c.position()), true) != null) {
                impressions.incrementAndGet();
            }
        }
        for (Card c : view.cards()) {
            boolean match = liked.contains(c.category());
            if (rnd.nextDouble() >= clickProbability(c.position(), match)) continue;
            if (tracker.track(user.userId(), new EventTracker.Input("click", c.itemId(), rid, slot, c.position()), true) != null) {
                clicks.incrementAndGet();
            }
            if (rnd.nextDouble() < (match ? BUY_IF_MATCH : BUY_OTHERWISE)) {
                try {
                    shop.purchase(user, c.itemId(), rid, slot, c.position(), true);
                    purchases.incrementAndGet();
                } catch (ShopException e) {
                    // 이미 보유 / 골드 부족 → 구매 포기 (실제 유저와 같다)
                }
            }
        }
    }

    /** 위치가 아래일수록 덜 눌린다 (position bias). 1번 카드 = 1.0, 10번 카드 ≈ 0.47 */
    static double clickProbability(int position, boolean match) {
        double decay = 1.0 / (1.0 + 0.125 * (position - 1));
        return Math.min(1.0, BASE_CLICK * decay * (match ? MATCH_BOOST : 1.0));
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", running.get());
        m.put("plannedSessions", plannedSessions);
        m.put("sessions", sessions.get());
        m.put("impressions", impressions.get());
        m.put("clicks", clicks.get());
        m.put("purchases", purchases.get());
        m.put("bffFallbackSessions", bffFallbackSessions.get());
        m.put("newUsers", newUsers.get());
        m.put("startedAt", startedAt);
        m.put("finishedAt", finishedAt);
        m.put("error", error);
        PreferenceModel pm = prefs;
        m.put("preferenceSource", pm == null ? "not-loaded" : pm.historyBased() ? "history(" + pm.historyUsers() + " users)" : "hash");
        return m;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    @PreDestroy
    void shutdown() {
        stopRequested.set(true);
        executor.shutdownNow();
    }
}
