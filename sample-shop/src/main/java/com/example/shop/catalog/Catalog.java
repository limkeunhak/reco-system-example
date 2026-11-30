package com.example.shop.catalog;

import com.example.shop.config.ShopProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 게임 서버가 들고 있는 상품 마스터.
 * 게임 서버는 추천 서버와 별개로 상품 정보를 갖고 있어야 한다 → 추천 서버가 죽어도 상품 상세·구매·기본 진열이 가능하다.
 *
 * <p>기본은 파이프라인이 만든 "현재" 상품 파일(../data/raw/items/items.csv)이고, 파일이 바뀌면 주기적으로 다시 읽는다.
 * 예전 기본값(빌드 시점 스냅샷)으로는 파이프라인이 상품을 새로 만들면 게임 서버와 추천 서버의 상품 목록이 어긋나,
 * 게임 서버가 보낸 이벤트를 추천 서버가 "없는 상품"(400)으로 거절했다. 실무에서도 상품 마스터는 한 곳(상점/게임 DB)이 원본이고
 * 나머지는 복제·동기화한다는 점이 핵심이다.
 */
@Component
public class Catalog {

    private static final Logger log = LoggerFactory.getLogger(Catalog.class);
    private final AtomicReference<Map<Long, Item>> items = new AtomicReference<>(Map.of());
    private final String file;
    private volatile long loadedMtime = -1;
    private volatile String source = "";

    @Autowired
    public Catalog(ShopProperties props) {
        this.file = props.catalog().file();
        reloadIfChanged();
    }

    public Catalog(List<Item> list) {
        this.file = null;
        set(list, "list");
    }

    public Optional<Item> find(long itemId) {
        return Optional.ofNullable(items.get().get(itemId));
    }

    public List<Item> all() {
        return List.copyOf(items.get().values());
    }

    public int size() {
        return items.get().size();
    }

    /** 어디서 읽었나 (파일 경로 또는 스냅샷) — /api/ops 에 노출 */
    public String source() {
        return source;
    }

    /** 파일이 바뀌었으면 다시 읽는다. 읽다 실패하면 이전 목록을 유지한다. @return 다시 읽었으면 true */
    @Scheduled(fixedDelayString = "${shop.catalog.reload-interval:30s}", initialDelayString = "${shop.catalog.reload-interval:30s}")
    public synchronized boolean reloadIfChanged() {
        try {
            Path p = file == null || file.isBlank() ? null : Path.of(file);
            if (p != null && Files.exists(p)) {
                long mtime = Files.getLastModifiedTime(p).toMillis();
                if (mtime == loadedMtime) return false;
                List<Item> list;
                try (InputStream in = Files.newInputStream(p)) {
                    list = parse(in);
                }
                if (list.isEmpty()) {
                    log.warn("상품 파일이 비어 있어 이전 목록 유지: {}", p.toAbsolutePath());
                    return false;
                }
                set(list, p.toAbsolutePath().normalize().toString());
                loadedMtime = mtime;
                log.info("상품 마스터 로드: {} ({}개)", source, list.size());
                return true;
            }
            if (items.get().isEmpty()) {
                log.info("상품 파일 없음({}) → classpath:catalog/items.csv (스냅샷)", file);
                try (InputStream in = new ClassPathResource("catalog/items.csv").getInputStream()) {
                    set(parse(in), "classpath:catalog/items.csv");
                }
                return true;
            }
            return false;
        } catch (IOException | RuntimeException e) {
            if (items.get().isEmpty()) throw new UncheckedIOException("상품 마스터를 읽을 수 없습니다", e instanceof IOException io ? io : new IOException(e));
            log.warn("상품 마스터 재로딩 실패 (이전 목록 유지): {}", e.toString());
            return false;
        }
    }

    private void set(List<Item> list, String from) {
        Map<Long, Item> m = new LinkedHashMap<>();
        list.forEach(i -> m.put(i.itemId(), i));
        items.set(Collections.unmodifiableMap(m));
        source = from;
    }

    /** item_id,name,category,price,on_sale,one_time,released_at */
    static List<Item> parse(InputStream in) throws IOException {
        List<Item> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line = r.readLine(); // header
            while ((line = r.readLine()) != null) {
                if (line.isBlank()) continue;
                String[] f = line.split(",", -1);
                out.add(new Item(Long.parseLong(f[0].trim()), f[1].trim(), f[2].trim(), Integer.parseInt(f[3].trim()),
                        Boolean.parseBoolean(f[4].trim()), Boolean.parseBoolean(f[5].trim())));
            }
        }
        return out;
    }
}
