package com.example.recsys.pipeline.model;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/** 점수 상위 K 개 추출 (최소 힙). 전체 정렬 O(n log n) 대신 O(n log k). 점수가 같으면 itemId 오름차순으로 고정해 결과를 재현 가능하게 한다. */
public final class TopK {
    private static final Comparator<Scored> ORDER =
            Comparator.comparingDouble(Scored::score).reversed().thenComparingLong(Scored::itemId);

    private TopK() {}

    public static List<Scored> of(Iterable<Scored> scored, int k) {
        PriorityQueue<Scored> heap = new PriorityQueue<>(ORDER.reversed());
        for (Scored s : scored) {
            heap.offer(s);
            if (heap.size() > k) heap.poll();
        }
        List<Scored> out = new ArrayList<>(heap);
        out.sort(ORDER);
        return out;
    }
}
