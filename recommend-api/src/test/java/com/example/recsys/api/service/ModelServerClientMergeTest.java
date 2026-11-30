package com.example.recsys.api.service;

import com.example.recsys.api.domain.ScoredItem;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ModelServerClientMergeTest {

    private final List<ScoredItem> head = List.of(new ScoredItem(1, 0.9), new ScoredItem(2, 0.8), new ScoredItem(3, 0.7));
    private final List<ScoredItem> tail = List.of(new ScoredItem(4, 0.1));

    @Test
    void reordersHeadKeepsMissingAndTail() {
        var res = new ModelServerClient.Response("v1", List.of(new ModelServerClient.ResponseItem(3, 2.0), new ModelServerClient.ResponseItem(1, 1.0)));
        assertThat(ModelServerClient.merge(head, tail, res)).extracting(ScoredItem::itemId).containsExactly(3L, 1L, 2L, 4L);
    }

    @Test
    void rejectsUnknownItems() {
        // 모델 서버가 후보에 없던 상품을 끼워 넣으면 (버그/버전 불일치) 응답 전체를 버린다
        var res = new ModelServerClient.Response("v1", List.of(new ModelServerClient.ResponseItem(99, 2.0)));
        assertThat(ModelServerClient.merge(head, tail, res)).isNull();
        assertThat(ModelServerClient.merge(head, tail, null)).isNull();
    }
}
