package com.example.recsys.api.domain;

/** 유저의 게임 내 상태 (캠페인 대상 조건 판단용) */
public record UserProfile(long userId, int level, String payTier) {}
