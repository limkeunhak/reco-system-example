package com.example.recsys.pipeline.model;

/** (상품, 점수) 쌍. 모든 모델의 출력 단위. */
public record Scored(long itemId, double score) {}
