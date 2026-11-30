package com.example.shop.shop;

import com.example.shop.catalog.Catalog;
import com.example.shop.catalog.Item;
import com.example.shop.config.ShopProperties;
import com.example.shop.user.GameUser;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 게임 서버의 기본 진열 = 2차 fallback (마지막 방어선).
 *
 * recommend-api 도 내부에 fallback(인기도)이 있다 — 그건 "추천 서버가 살아 있지만 개인화 결과가 없을 때" 의 1차 방어선이다.
 * 추천 서버 자체가 죽었거나 느리면 1차 방어선은 아무 소용이 없다. 그래서 게임 서버가 추천 서버 없이도
 * 상점을 그릴 수 있는 고정 목록(운영자가 정한 기본 진열)을 갖고 있어야 한다.
 * 이 목록은 추천 서버/DB 에 의존하지 않는다 (설정 + 게임 서버 상품 마스터만 사용).
 */
@Component
public class DefaultDisplay {

    public static final String SOURCE = "bff_default";

    private final Catalog catalog;
    private final Map<String, List<Long>> lists;

    public DefaultDisplay(Catalog catalog, ShopProperties props) {
        this.catalog = catalog;
        this.lists = props.defaultDisplay();
    }

    public Set<String> slots() {
        return lists.keySet();
    }

    public boolean knows(String slot) {
        return lists.containsKey(slot);
    }

    /** 판매 중이고, 1회성인데 이미 가진 게 아니고, exclude 에 없는 상품을 순서대로 최대 n 개. */
    public List<Item> pick(String slot, GameUser user, Set<Long> exclude, int n) {
        List<Item> out = new ArrayList<>();
        Set<Long> used = new LinkedHashSet<>(exclude);
        for (long id : lists.getOrDefault(slot, List.of())) {
            if (out.size() >= n) break;
            catalog.find(id).filter(i -> usable(i, user) && !used.contains(i.itemId())).ifPresent(i -> {
                out.add(i);
                used.add(i.itemId());
            });
        }
        return out;
    }

    /** 연관 상품 fallback: 같은 카테고리의 판매 중 상품 */
    public List<Item> sameCategory(Item base, GameUser user, int n) {
        return catalog.all().stream()
                .filter(i -> i.category().equals(base.category()) && i.itemId() != base.itemId() && usable(i, user))
                .limit(n).toList();
    }

    static boolean usable(Item i, GameUser user) {
        return i.onSale() && !(i.oneTime() && user.owns(i.itemId()));
    }
}
