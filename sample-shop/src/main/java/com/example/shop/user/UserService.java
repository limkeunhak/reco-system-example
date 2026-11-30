package com.example.shop.user;

import com.example.shop.web.ShopException;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 로그인 흉내 + 유저 상태 저장소 (메모리).
 * 샘플 유저 id 는 파이프라인 합성 데이터(data/raw/users/users.csv)에 실제로 있는 유저라서 개인화 후보가 있다.
 * "신규 유저" 는 학습 데이터에 없는 id → recommend-api 가 cold start(NO_CANDIDATES) 로 인기도를 준다.
 */
@Service
public class UserService {

    public static final long NEW_USER_ID = 990_001L;

    private final Map<Long, GameUser> sampleUsers = new LinkedHashMap<>();
    /** 시뮬레이터 가상 유저. 샘플 유저 지갑과 섞이지 않게 따로 둔다. */
    private final Map<Long, GameUser> virtualUsers = new ConcurrentHashMap<>();

    public UserService() {
        add(new GameUser(1, "초보 모험가", 10, "LOW", "레벨 10 · 소액 결제", 150_000, false));
        add(new GameUser(9, "중견 길드원", 57, "MID", "레벨 57 · 중간 결제", 400_000, false));
        add(new GameUser(5, "큰손 수집가", 10, "WHALE", "레벨 10 · 고액 결제", 3_000_000, false));
        add(new GameUser(28, "만렙 무과금", 73, "NONE", "레벨 73 · 무과금", 50_000, false));
        add(new GameUser(NEW_USER_ID, "신규 유저", 1, "NONE", "방금 가입 · 이력 없음 (cold start)", 50_000, false));
    }

    private void add(GameUser u) {
        sampleUsers.put(u.userId(), u);
    }

    public Collection<GameUser> sampleUsers() {
        return sampleUsers.values();
    }

    public boolean isSampleUser(long userId) {
        return sampleUsers.containsKey(userId);
    }

    /**
     * 실무라면 세션 토큰/JWT 를 검증해서 userId 를 꺼낸다. 여기서는 X-User-Id 헤더를 그대로 믿는다 (학습용).
     * 핵심은 "userId 를 클라이언트가 추천 서버에 직접 주지 않는다" 는 점 — 게임 서버가 인증된 userId 로 대신 부른다.
     */
    public GameUser require(Long userId) {
        if (userId == null) throw new ShopException(org.springframework.http.HttpStatus.UNAUTHORIZED, "NOT_LOGGED_IN", "유저를 먼저 선택하세요");
        GameUser u = sampleUsers.get(userId);
        if (u == null) u = virtualUsers.get(userId);
        if (u == null) throw ShopException.notFound("UNKNOWN_USER", "알 수 없는 유저: " + userId);
        return u;
    }

    public GameUser virtual(long userId) {
        return virtualUsers.computeIfAbsent(userId,
                id -> new GameUser(id, "가상유저-" + id, 30, "SIM", "시뮬레이터", 10_000_000, true));
    }

    public void resetVirtualUsers() {
        virtualUsers.clear();
    }
}
