package com.example.recsys.pipeline.stage;

import com.example.recsys.pipeline.PipelineProperties;
import org.springframework.stereotype.Component;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * 1단계 generate: "게임 서버 로그" 를 흉내 낸 합성 원천 데이터를 CSV 로 만든다.
 *
 * <p>추천이 의미 있게 학습되려면 데이터에 숨은 패턴이 있어야 한다. 그래서:
 * <ul>
 *   <li>유저마다 선호 카테고리 2개, 선호 테마 2개가 숨어 있다 (예: "할로윈" 테마 코스튬/펫을 좋아함).</li>
 *   <li>상품마다 품질(quality)이 있어 전반적으로 잘 팔리는 상품과 아닌 상품이 갈린다 → 인기도 모델이 먹힌다.</li>
 *   <li>같은 테마 상품을 같이 사는 경향 → Item-CF(공동 구매) 가 먹힌다.</li>
 *   <li>최근 출시 상품, 판매 종료 상품, 최근 가입(cold-start) 유저가 섞여 있다.</li>
 *   <li>실제 로그처럼 지저분한 데이터도 섞는다: 중복 전송, 존재하지 않는 상품 ID, 대문자 이벤트 타입.</li>
 * </ul>
 * 고정 seed 를 쓰므로 같은 설정이면 항상 같은 데이터가 나온다 (재현성).
 */
@Component
public class GenerateStage implements Stage {

    static final String[] CATEGORIES = {"COSTUME", "WEAPON_ENHANCE", "PACKAGE", "CONSUMABLE", "PET", "MOUNT"};
    private static final String[] CATEGORY_KO = {"코스튬", "무기강화석", "패키지", "소모품", "펫", "탈것"};
    private static final int[][] PRICE_RANGE = {{15000, 45000}, {1000, 9000}, {9900, 99000}, {500, 5000}, {12000, 30000}, {20000, 60000}};
    private static final String[] THEMES = {"벚꽃", "여름바다", "할로윈", "크리스마스", "암흑기사", "용의계곡",
            "천상", "사이버", "해적", "고대유적", "눈꽃", "황금"};
    private static final String[] PAY_TIERS = {"NONE", "LOW", "MID", "WHALE"};
    private static final double[] PAY_TIER_BONUS = {-1.0, 0.0, 0.6, 1.2};
    private static final int SLATE_SIZE = 8; // 상점 화면 한 번에 노출되는 상품 수
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    record GenItem(long id, String name, int cat, int theme, int price, boolean oneTime,
                   LocalDate releasedAt, LocalDate saleEndAt, double quality) {
        boolean availableOn(LocalDate d) {
            return !d.isBefore(releasedAt) && (saleEndAt == null || d.isBefore(saleEndAt));
        }
    }

    record GenUser(long id, int level, LocalDate signupDate, int payTier, Set<Integer> favCats,
                   Set<Integer> favThemes, int sessions) {}

    record Event(String eventId, LocalDateTime ts, long userId, long itemId, String type, String slot, String sessionId) {}

    private final PipelineProperties.Generate cfg;
    private final Path rawDir;

    public GenerateStage(PipelineProperties props) {
        this.cfg = props.generate();
        this.rawDir = Path.of(props.dataDir(), "raw");
    }

    @Override
    public String name() {
        return "generate";
    }

    @Override
    public String run() throws IOException {
        Random rnd = new Random(cfg.seed());
        LocalDate end = (cfg.endDate() == null || cfg.endDate().isBlank()) ? LocalDate.now() : LocalDate.parse(cfg.endDate());
        LocalDate start = end.minusDays(cfg.days());

        List<GenItem> items = generateItems(rnd, start, end);
        List<GenUser> users = generateUsers(rnd, start, end);
        List<Event> events = generateEvents(rnd, users, items, start, end);

        // 이전 실행 결과를 지우고 새로 쓴다. (API 가 수집한 api-events/ 는 건드리지 않는다 → 피드백 루프 보존)
        for (String sub : List.of("users", "items", "events")) deleteDir(rawDir.resolve(sub));
        writeUsers(users);
        writeItems(items);
        int files = writeEvents(events);

        long imp = events.stream().filter(e -> e.type.equalsIgnoreCase("impression")).count();
        long clk = events.stream().filter(e -> e.type.equalsIgnoreCase("click")).count();
        long pur = events.stream().filter(e -> e.type.equalsIgnoreCase("purchase")).count();
        return String.format("users=%d items=%d events=%d (impression=%d click=%d purchase=%d) files=%d 기간=%s~%s",
                users.size(), items.size(), events.size(), imp, clk, pur, files, start, end);
    }

    private List<GenItem> generateItems(Random rnd, LocalDate start, LocalDate end) {
        List<GenItem> items = new ArrayList<>();
        int[] seqPerCat = new int[CATEGORIES.length];
        for (long id = 1; id <= cfg.items(); id++) {
            int cat = rnd.nextInt(CATEGORIES.length);
            int theme = rnd.nextInt(THEMES.length);
            int[] pr = PRICE_RANGE[cat];
            int price = (pr[0] + rnd.nextInt(pr[1] - pr[0])) / 100 * 100;
            // 코스튬/펫/탈것은 한 번 사면 끝(보유형). 패키지는 절반이 "1회 한정". 소모품/강화석은 반복 구매.
            boolean oneTime = switch (CATEGORIES[cat]) {
                case "COSTUME", "PET", "MOUNT" -> true;
                case "PACKAGE" -> rnd.nextBoolean();
                default -> false;
            };
            // 15% 는 최근 30일 안에 출시된 신상품 (학습 데이터가 적다 = 아이템 cold-start)
            LocalDate released = rnd.nextDouble() < 0.15
                    ? end.minusDays(rnd.nextInt(30))
                    : start.minusDays(rnd.nextInt(365));
            // 8% 는 기간 중간에 판매 종료 (평가 기간 전에 종료되도록 앞쪽 20~70일 사이)
            LocalDate saleEnd = rnd.nextDouble() < 0.08 ? start.plusDays(20 + rnd.nextInt(50)) : null;
            if (saleEnd != null && !saleEnd.isAfter(released)) saleEnd = null;
            double quality = rnd.nextGaussian();
            String name = String.format("%s %s %03d", THEMES[theme], CATEGORY_KO[cat], seqPerCat[cat]++ + 1);
            items.add(new GenItem(id, name, cat, theme, price, oneTime, released, saleEnd, quality));
        }
        return items;
    }

    private List<GenUser> generateUsers(Random rnd, LocalDate start, LocalDate end) {
        List<GenUser> users = new ArrayList<>();
        for (long id = 1; id <= cfg.users(); id++) {
            double r = rnd.nextDouble();
            LocalDate signup;
            int sessions;
            double activity = Math.exp(Math.log(8) + 0.8 * rnd.nextGaussian()); // 로그정규: 소수의 헤비 유저
            if (r < 0.06) {           // 6%: 최근 10일 내 신규 가입 → 이벤트가 거의 없음 (유저 cold-start)
                signup = end.minusDays(rnd.nextInt(10));
                sessions = rnd.nextInt(3);
            } else if (r < 0.20) {    // 14%: 기간 중 가입
                signup = start.plusDays(rnd.nextInt(Math.max(1, cfg.days() - 10)));
                sessions = (int) Math.round(activity * java.time.temporal.ChronoUnit.DAYS.between(signup, end) / cfg.days());
            } else {                  // 나머지: 기존 유저
                signup = start.minusDays(1 + rnd.nextInt(700));
                sessions = (int) Math.round(activity);
            }
            int level = Math.min(100, 1 + (int) Math.abs(rnd.nextGaussian() * 35));
            double t = rnd.nextDouble();
            int tier = t < 0.5 ? 0 : t < 0.8 ? 1 : t < 0.95 ? 2 : 3;
            users.add(new GenUser(id, level, signup, tier,
                    pickDistinct(rnd, 2, CATEGORIES.length), pickDistinct(rnd, 2, THEMES.length), Math.min(sessions, 80)));
        }
        return users;
    }

    private List<Event> generateEvents(Random rnd, List<GenUser> users, List<GenItem> items, LocalDate start, LocalDate end) {
        int n = items.size();
        // 기존 상점 노출 로직 흉내: 절반은 "전체 인기 상품" 위주로 노출
        double[] popCdf = cdf(items.stream().mapToDouble(i -> Math.exp(0.9 * i.quality)).toArray());
        List<Event> events = new ArrayList<>();
        long seq = 0;
        for (GenUser u : users) {
            double[] affinity = new double[n];
            for (int k = 0; k < n; k++) affinity[k] = affinity(u, items.get(k));
            // 나머지 절반은 "유저가 스스로 찾아본 상품" (선호도 높은 쪽으로 치우침)
            double[] affCdf = cdf(java.util.Arrays.stream(affinity).map(a -> Math.exp(1.3 * a)).toArray());
            Set<Long> owned = new HashSet<>();
            LocalDateTime from = (u.signupDate.isAfter(start) ? u.signupDate : start).atStartOfDay();
            long spanSec = java.time.Duration.between(from, end.atStartOfDay()).getSeconds();
            if (spanSec <= 0) continue;

            List<LocalDateTime> sessionTimes = new ArrayList<>();
            for (int s = 0; s < u.sessions; s++) sessionTimes.add(from.plusSeconds((long) (rnd.nextDouble() * spanSec)));
            sessionTimes.sort(Comparator.naturalOrder()); // 보유 상태가 시간 순으로 쌓이도록

            for (LocalDateTime sessionTs : sessionTimes) {
                String sessionId = "s" + u.id + "_" + sessionTs.toLocalDate() + "_" + rnd.nextInt(100000);
                Set<Integer> slate = new HashSet<>();
                for (int tries = 0; slate.size() < SLATE_SIZE && tries < 60; tries++) {
                    int idx = sample(rnd, rnd.nextBoolean() ? popCdf : affCdf);
                    if (items.get(idx).availableOn(sessionTs.toLocalDate())) slate.add(idx);
                }
                int pos = 0;
                for (int idx : slate) {
                    GenItem it = items.get(idx);
                    LocalDateTime ts = sessionTs.plusSeconds(pos++ * 2L);
                    events.add(new Event(String.format("g%09d", ++seq), ts, u.id, it.id, "impression", "shop_main", sessionId));
                    boolean alreadyOwned = it.oneTime && owned.contains(it.id);
                    double pClick = sigmoid(-3.2 + 1.1 * affinity[idx]) * (alreadyOwned ? 0.3 : 1.0);
                    if (rnd.nextDouble() >= pClick) continue;
                    events.add(new Event(String.format("g%09d", ++seq), ts.plusSeconds(3 + rnd.nextInt(20)), u.id, it.id, "click", "shop_main", sessionId));
                    if (alreadyOwned) continue;
                    double pBuy = sigmoid(-1.6 + 0.7 * affinity[idx] + PAY_TIER_BONUS[u.payTier] - 0.5 * Math.log(it.price / 5000.0));
                    if (rnd.nextDouble() < pBuy) {
                        events.add(new Event(String.format("g%09d", ++seq), ts.plusSeconds(30 + rnd.nextInt(120)), u.id, it.id, "purchase", "shop_main", sessionId));
                        if (it.oneTime) owned.add(it.id);
                    }
                }
            }
        }
        // ── 지저분한 로그 흉내 (transform 단계의 정제 대상) ──
        int base = events.size();
        for (int k = 0; k < base / 200; k++) events.add(events.get(rnd.nextInt(base)));          // 0.5% 중복 전송
        for (int k = 0; k < base / 1000; k++) {                                                   // 0.1% 없는 상품
            Event e = events.get(rnd.nextInt(base));
            events.add(new Event(String.format("g%09d", ++seq), e.ts, e.userId, 99999, e.type, e.slot, e.sessionId));
        }
        for (int k = 0; k < base / 1000; k++) {                                                   // 대문자 타입
            int at = rnd.nextInt(base);
            Event e = events.get(at);
            events.set(at, new Event(e.eventId, e.ts, e.userId, e.itemId, e.type.toUpperCase(), e.slot, e.sessionId));
        }
        events.sort(Comparator.comparing(Event::ts));
        return events;
    }

    /** 숨은 선호도. 선호 카테고리 +1.3, 선호 테마 +1.6, 상품 품질 +0.5*quality */
    private static double affinity(GenUser u, GenItem i) {
        return (u.favCats.contains(i.cat) ? 1.3 : 0) + (u.favThemes.contains(i.theme) ? 1.6 : 0) + 0.5 * i.quality;
    }

    // ── 파일 쓰기 ──

    private void writeUsers(List<GenUser> users) throws IOException {
        Path f = rawDir.resolve("users/users.csv");
        Files.createDirectories(f.getParent());
        try (BufferedWriter w = Files.newBufferedWriter(f, StandardCharsets.UTF_8)) {
            w.write("user_id,level,signup_date,pay_tier\n");
            for (GenUser u : users) w.write(u.id + "," + u.level + "," + u.signupDate + "," + PAY_TIERS[u.payTier] + "\n");
        }
    }

    private void writeItems(List<GenItem> items) throws IOException {
        Path f = rawDir.resolve("items/items.csv");
        Files.createDirectories(f.getParent());
        try (BufferedWriter w = Files.newBufferedWriter(f, StandardCharsets.UTF_8)) {
            w.write("item_id,name,category,price,on_sale,one_time,released_at\n");
            for (GenItem i : items) {
                w.write(i.id + "," + i.name + "," + CATEGORIES[i.cat] + "," + i.price + "," + (i.saleEndAt == null)
                        + "," + i.oneTime + "," + i.releasedAt + "\n");
            }
        }
    }

    /** 게임 서버가 날짜별로 로그 파일을 롤링하는 것처럼 일자별 파일로 나눠 쓴다. */
    private int writeEvents(List<Event> events) throws IOException {
        Path dir = rawDir.resolve("events");
        Files.createDirectories(dir);
        Map<LocalDate, List<Event>> byDay = new TreeMap<>();
        for (Event e : events) byDay.computeIfAbsent(e.ts.toLocalDate(), d -> new ArrayList<>()).add(e);
        for (var entry : byDay.entrySet()) {
            try (BufferedWriter w = Files.newBufferedWriter(dir.resolve("events_" + entry.getKey() + ".csv"), StandardCharsets.UTF_8)) {
                w.write("event_id,ts,user_id,item_id,event_type,slot,session_id\n");
                for (Event e : entry.getValue()) {
                    w.write(e.eventId + "," + TS.format(e.ts) + "," + e.userId + "," + e.itemId + "," + e.type + "," + e.slot + "," + e.sessionId + "\n");
                }
            }
        }
        return byDay.size();
    }

    // ── 유틸 ──

    private static Set<Integer> pickDistinct(Random rnd, int k, int bound) {
        Set<Integer> s = new HashSet<>();
        while (s.size() < k) s.add(rnd.nextInt(bound));
        return s;
    }

    private static double[] cdf(double[] w) {
        double[] c = new double[w.length];
        double acc = 0;
        for (int i = 0; i < w.length; i++) c[i] = (acc += w[i]);
        for (int i = 0; i < w.length; i++) c[i] /= acc;
        return c;
    }

    private static int sample(Random rnd, double[] cdf) {
        int idx = java.util.Arrays.binarySearch(cdf, rnd.nextDouble());
        return Math.min(idx >= 0 ? idx : -idx - 1, cdf.length - 1);
    }

    private static double sigmoid(double x) {
        return 1.0 / (1.0 + Math.exp(-x));
    }

    private static void deleteDir(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }
}
