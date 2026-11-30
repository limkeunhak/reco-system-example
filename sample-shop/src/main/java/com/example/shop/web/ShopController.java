package com.example.shop.web;

import com.example.shop.abtest.AbStats;
import com.example.shop.catalog.Catalog;
import com.example.shop.event.EventForwarder;
import com.example.shop.event.EventStore;
import com.example.shop.event.EventTracker;
import com.example.shop.event.ShopEvent;
import com.example.shop.recapi.RecommendApiClient;
import com.example.shop.shop.ShopService;
import com.example.shop.shop.ShopViews;
import com.example.shop.sim.TrafficSimulator;
import com.example.shop.user.GameUser;
import com.example.shop.user.UserService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 게임 클라이언트(브라우저)가 부르는 게임 서버 API. 클라이언트는 recommend-api 주소조차 모른다.
 * 로그인 흉내: 클라이언트가 고른 유저 id 를 X-User-Id 헤더로 보낸다 (실무에선 세션 토큰 → 서버가 userId 를 꺼냄).
 */
@RestController
@RequestMapping("/api")
public class ShopController {

    static final String USER_HEADER = "X-User-Id";

    private final UserService users;
    private final ShopService shop;
    private final EventTracker tracker;
    private final EventStore store;
    private final EventForwarder forwarder;
    private final TrafficSimulator simulator;
    private final Catalog catalog;
    private final RecommendApiClient client;

    public ShopController(UserService users, ShopService shop, EventTracker tracker, EventStore store,
                          EventForwarder forwarder, TrafficSimulator simulator, Catalog catalog, RecommendApiClient client) {
        this.users = users;
        this.shop = shop;
        this.tracker = tracker;
        this.store = store;
        this.forwarder = forwarder;
        this.simulator = simulator;
        this.catalog = catalog;
        this.client = client;
    }

    @GetMapping("/users")
    public List<ShopViews.UserSummary> sampleUsers() {
        return users.sampleUsers().stream().map(shop::summary).toList();
    }

    @GetMapping("/me")
    public Map<String, Object> me(@RequestHeader(value = USER_HEADER, required = false) Long userId) {
        GameUser u = users.require(userId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("user", shop.summary(u));
        m.put("inventory", u.inventory().entrySet().stream().map(e -> {
            var item = catalog.find(e.getKey()).orElse(null);
            return Map.of("itemId", e.getKey(), "count", e.getValue(),
                    "name", item == null ? "?" : item.name(), "category", item == null ? "?" : item.category());
        }).toList());
        return m;
    }

    @PostMapping("/users/{userId}/reset")
    public ShopViews.UserSummary reset(@PathVariable long userId) {
        GameUser u = users.require(userId);
        u.reset();
        return shop.summary(u);
    }

    @GetMapping("/shop")
    public ShopViews.ShopView shopMain(@RequestHeader(value = USER_HEADER, required = false) Long userId,
                                       @RequestParam(defaultValue = "shop_main") String slot) {
        return shop.shop(users.require(userId), slot);
    }

    @GetMapping("/items/{itemId}")
    public ShopViews.ItemView item(@RequestHeader(value = USER_HEADER, required = false) Long userId, @PathVariable long itemId) {
        return shop.item(users.require(userId), itemId);
    }

    public record PurchaseRequest(long itemId, String requestId, String slot, Integer position) {}

    @PostMapping("/purchase")
    public ShopViews.PurchaseResult purchase(@RequestHeader(value = USER_HEADER, required = false) Long userId,
                                             @RequestBody PurchaseRequest req) {
        return shop.purchase(users.require(userId), req.itemId(), req.requestId(), req.slot(), req.position(), false);
    }

    public record EventBatch(List<EventTracker.Input> events) {}

    /** 클라이언트가 모아 보낸 노출/클릭 이벤트. 구매는 /purchase 에서 서버가 직접 기록하므로 여기선 받지 않는다. */
    @PostMapping("/events")
    public Map<String, Object> events(@RequestHeader(value = USER_HEADER, required = false) Long userId,
                                      @RequestBody EventBatch batch) {
        GameUser u = users.require(userId);
        int accepted = 0, duplicates = 0;
        for (EventTracker.Input in : batch.events() == null ? List.<EventTracker.Input>of() : batch.events()) {
            if ("purchase".equalsIgnoreCase(in.eventType())) throw new IllegalArgumentException("purchase 는 /api/purchase 로 보내세요");
            if (tracker.track(u.userId(), in, false) != null) accepted++;
            else duplicates++;
        }
        return Map.of("accepted", accepted, "duplicates", duplicates);
    }

    @GetMapping("/ab-stats")
    public AbStats.Report abStats(@RequestParam(defaultValue = "all") String traffic) {
        Predicate<ShopEvent> filter = switch (traffic) {
            case "real" -> e -> !e.simulated();
            case "simulated" -> ShopEvent::simulated;
            default -> e -> true;
        };
        return AbStats.compute(store.snapshot(), filter);
    }

    @PostMapping("/ab-stats/reset")
    public Map<String, Object> resetStats() {
        store.clear();
        tracker.clearDedup();
        users.resetVirtualUsers();
        return Map.of("cleared", true);
    }

    @PostMapping("/simulate")
    public Map<String, Object> simulate(@RequestBody(required = false) TrafficSimulator.Request req) {
        return simulator.start(req == null ? new TrafficSimulator.Request(null, null, null, null) : req);
    }

    @GetMapping("/simulate/status")
    public Map<String, Object> simulateStatus() {
        return simulator.status();
    }

    @PostMapping("/simulate/stop")
    public Map<String, Object> simulateStop() {
        simulator.stop();
        return simulator.status();
    }

    /** 운영 정보: 추천 서버 주소, 이벤트 전달 큐 상태 */
    @GetMapping("/ops")
    public Map<String, Object> ops() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("recommendApi", client.baseUrl());
        m.put("catalogItems", catalog.size());
        m.put("catalogSource", catalog.source());
        m.put("localEvents", store.size());
        m.put("forwarder", forwarder.stats());
        return m;
    }
}
