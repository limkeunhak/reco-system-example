package com.example.recsys.pipeline.eval;

public record EvalResult(String algorithm, String segment, int k, int users,
                         double precision, double recall, double ndcg, double hitRate, double coverage) {}
