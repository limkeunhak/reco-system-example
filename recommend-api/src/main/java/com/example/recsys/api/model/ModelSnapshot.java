package com.example.recsys.api.model;

import com.example.recsys.api.domain.ScoredItem;

import java.time.Instant;
import java.util.List;

/**
 * 현재 서빙 중인 모델 버전 + 그 버전의 인기 목록(메모리 보관).
 * 인기 목록을 메모리에 들고 있는 이유: DB 가 죽어도 fallback 은 나가야 하기 때문 (last-known-good).
 */
public record ModelSnapshot(String version, List<ScoredItem> popular, Instant loadedAt) {}
