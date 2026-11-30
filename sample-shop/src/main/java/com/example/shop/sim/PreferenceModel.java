package com.example.shop.sim;

import com.example.shop.catalog.Catalog;
import com.example.shop.catalog.Item;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

/**
 * 가상 유저의 선호 카테고리 (2개).
 * 과거 행동 로그(data/raw/events/*.csv)가 있으면 그 유저가 많이 클릭·구매한 카테고리를 쓰고,
 * 없으면 userId 로 정해지는 의사난수로 고른다.
 * 과거 로그 기반으로 하면 "학습 데이터의 취향 = 시뮬레이션 취향" 이 되어, 개인화(item_cf)가 실제로 더 잘 맞히는지 볼 수 있다.
 */
public class PreferenceModel {

    private static final Logger log = LoggerFactory.getLogger(PreferenceModel.class);
    static final List<String> CATEGORIES = List.of("COSTUME", "WEAPON_ENHANCE", "PACKAGE", "CONSUMABLE", "PET", "MOUNT");

    private final Map<Long, List<String>> fromHistory;

    public PreferenceModel(Map<Long, List<String>> fromHistory) {
        this.fromHistory = fromHistory;
    }

    public boolean historyBased() {
        return !fromHistory.isEmpty();
    }

    public int historyUsers() {
        return fromHistory.size();
    }

    public List<String> preferred(long userId) {
        List<String> h = fromHistory.getOrDefault(userId, List.of());
        if (h.size() >= 2) return h;
        // 이력이 부족하면 userId 로 정해지는 의사난수로 채운다 (같은 유저는 항상 같은 취향)
        List<String> shuffled = new ArrayList<>(CATEGORIES);
        java.util.Collections.shuffle(shuffled, new Random(userId * 31 + 7));
        List<String> out = new ArrayList<>(h);
        for (String c : shuffled) {
            if (out.size() >= 2) break;
            if (!out.contains(c)) out.add(c);
        }
        return List.copyOf(out);
    }

    /** event_id,ts,user_id,item_id,event_type,slot,session_id — click=1점, purchase=3점 */
    public static PreferenceModel load(String dir, Catalog catalog) {
        Map<Long, Map<String, Integer>> score = new HashMap<>();
        if (dir != null && !dir.isBlank() && Files.isDirectory(Path.of(dir))) {
            List<Path> files;
            try (Stream<Path> s = Files.list(Path.of(dir))) {
                files = s.filter(p -> p.toString().endsWith(".csv")).sorted().toList();
            } catch (IOException e) {
                files = List.of();
            }
            for (Path f : files) {
                try (BufferedReader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
                    r.readLine();
                    String line;
                    while ((line = r.readLine()) != null) {
                        String[] c = line.split(",", -1);
                        if (c.length < 5) continue;
                        int w = switch (c[4]) {
                            case "click" -> 1;
                            case "purchase" -> 3;
                            default -> 0;
                        };
                        if (w == 0) continue;
                        try {
                            Item it = catalog.find(Long.parseLong(c[3])).orElse(null);
                            if (it == null) continue;
                            score.computeIfAbsent(Long.parseLong(c[2]), k -> new HashMap<>()).merge(it.category(), w, Integer::sum);
                        } catch (NumberFormatException ignored) {
                            // 지저분한 로그 줄은 건너뛴다
                        }
                    }
                } catch (IOException e) {
                    log.warn("행동 로그 읽기 실패 {} : {}", f, e.toString());
                }
            }
        }
        Map<Long, List<String>> top = new HashMap<>();
        score.forEach((u, m) -> {
            List<Map.Entry<String, Integer>> es = new ArrayList<>(m.entrySet());
            es.sort(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
            top.put(u, es.stream().limit(2).map(Map.Entry::getKey).toList());
        });
        log.info("시뮬레이터 선호 카테고리: 행동 로그 기반 {}명 ({})", top.size(), dir);
        return new PreferenceModel(top);
    }
}
