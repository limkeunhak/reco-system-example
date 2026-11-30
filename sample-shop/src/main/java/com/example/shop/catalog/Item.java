package com.example.shop.catalog;

/** 상품 마스터 한 행. oneTime = 한 번 사면 다시 살 수 없는 상품(코스튬/탈것/펫 등). */
public record Item(long itemId, String name, String category, int price, boolean onSale, boolean oneTime) {}
