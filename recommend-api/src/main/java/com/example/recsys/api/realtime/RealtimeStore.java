package com.example.recsys.api.realtime;

import com.example.recsys.api.domain.ScoredItem;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 서버 여러 대가 "같이" 봐야 하는 실시간 상태.
 *
 * <ul>
 *   <li>최근 행동(실시간 피처): 방금 클릭/구매한 상품 → model-server 재랭킹 입력</li>
 *   <li>노출 빈도: 오늘 이 유저에게 이 상품을 몇 번 보여줬나 → 같은 상품 하루 N회 초과 노출 금지</li>
 *   <li>L2 캐시: 로컬 캐시(Caffeine, L1)에 없을 때 DB 대신 먼저 보는 공유 캐시</li>
 * </ul>
 *
 * 왜 로컬 캐시(Caffeine)만으로 부족한가? 서버가 10대면 유저의 클릭 이벤트는 그중 1대로만 들어간다.
 * 다음 추천 요청이 다른 서버로 가면 그 서버 메모리에는 클릭 기록이 없다. 노출 횟수도 서버마다 따로 세면 10배까지 새어 나간다.
 * 또 서버 재시작/배포 때마다 로컬 캐시가 비어 DB 에 요청이 몰린다(cold cache). 공유 저장소(Redis)가 이 문제를 푼다.
 *
 * 구현은 실패해도 예외를 던지지 않는다 (fail-open): 실시간 기능은 "있으면 더 좋은" 부가 기능이라 추천 자체를 막으면 안 된다.
 */
public interface RealtimeStore {

    /** 클릭/구매 같은 "관심 행동" 기록 */
    void recordInteraction(long userId, long itemId);

    /** 최근 행동 상품 (최신 먼저) */
    List<Long> recentItems(long userId, int limit);

    /** 노출 1회 기록 (오늘 날짜 기준) */
    void recordImpression(long userId, long itemId);

    /** 오늘 노출 횟수: 상품 → 횟수 */
    Map<Long, Integer> todayImpressions(long userId);

    Optional<List<ScoredItem>> getCachedCandidates(String key);

    void putCachedCandidates(String key, List<ScoredItem> candidates);

    /** 배치 갱신용 한 건: impression 이면 노출 횟수, 그 외(click/purchase)면 최근 행동 */
    record Update(long userId, long itemId, boolean impression) {}

    /** 여러 건을 한 번에. 기본 구현은 한 건씩, Redis 구현은 파이프라인 한 번 (4단계 리뷰 #13) */
    default void recordAll(List<Update> updates) {
        for (Update u : updates) {
            if (u.impression()) recordImpression(u.userId(), u.itemId());
            else recordInteraction(u.userId(), u.itemId());
        }
    }

    /** "redis" | "memory" (응답·admin 에 표시) */
    String backend();

    /** L2 캐시 값 직렬화: "itemId:score,itemId:score" (JSON 보다 작고 빠르다) */
    static String encode(List<ScoredItem> items) {
        StringBuilder sb = new StringBuilder();
        for (ScoredItem s : items) {
            if (!sb.isEmpty()) sb.append(',');
            sb.append(s.itemId()).append(':').append(s.score());
        }
        return sb.toString();
    }

    static List<ScoredItem> decode(String s) {
        if (s == null || s.isEmpty()) return List.of();
        return java.util.Arrays.stream(s.split(",")).map(p -> {
            int i = p.indexOf(':');
            return new ScoredItem(Long.parseLong(p.substring(0, i)), Double.parseDouble(p.substring(i + 1)));
        }).toList();
    }
}
