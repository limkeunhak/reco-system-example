package com.example.recsys.api.domain;

/** 모델이 준 (상품, 점수). 서빙 DB 의 rec_* 테이블 한 행. */
public record ScoredItem(long itemId, double score) {}
