package com.example.shop.user;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 게임 서버가 관리하는 유저 상태 (재화, 인벤토리). 실무에서는 게임 DB 에 있다.
 * 추천 서버는 이 상태의 "진실의 원천"이 아니다 → 보유 여부 최종 판단은 게임 서버가 한다.
 */
public class GameUser {

    private final long userId;
    private final String nickname;
    private final int level;
    private final String payTier;
    private final String description;
    private final long initialGold;
    private final boolean simulated;
    private long gold;
    /** itemId → 개수 (1회성 상품은 항상 1) */
    private final Map<Long, Integer> inventory = new LinkedHashMap<>();
    private final List<Long> purchaseHistory = new ArrayList<>();

    public GameUser(long userId, String nickname, int level, String payTier, String description, long gold, boolean simulated) {
        this.userId = userId;
        this.nickname = nickname;
        this.level = level;
        this.payTier = payTier;
        this.description = description;
        this.initialGold = gold;
        this.gold = gold;
        this.simulated = simulated;
    }

    public long userId() { return userId; }
    public String nickname() { return nickname; }
    public int level() { return level; }
    public String payTier() { return payTier; }
    public String description() { return description; }
    public boolean simulated() { return simulated; }

    public synchronized long gold() { return gold; }

    public synchronized boolean owns(long itemId) {
        return inventory.containsKey(itemId);
    }

    public synchronized Map<Long, Integer> inventory() {
        return Map.copyOf(inventory);
    }

    public synchronized List<Long> purchaseHistory() {
        return List.copyOf(purchaseHistory);
    }

    /** 재화 차감 + 인벤토리 추가를 한 번에 (원자적으로). 실패 사유를 문자열로 돌려준다, 성공이면 null. */
    public synchronized String buy(long itemId, int price, boolean oneTime) {
        if (oneTime && inventory.containsKey(itemId)) return "ALREADY_OWNED";
        if (gold < price) return "INSUFFICIENT_GOLD";
        gold -= price;
        inventory.merge(itemId, 1, Integer::sum);
        purchaseHistory.add(itemId);
        return null;
    }

    public synchronized void reset() {
        gold = initialGold;
        inventory.clear();
        purchaseHistory.clear();
    }
}
