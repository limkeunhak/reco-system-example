package com.example.recsys.api.domain;

public record Item(long itemId, String name, String category, int price, boolean onSale, boolean oneTime) {}
