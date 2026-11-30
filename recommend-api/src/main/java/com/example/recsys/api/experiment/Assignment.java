package com.example.recsys.api.experiment;

/** A/B 실험 배정 결과. 응답과 로그, 그리고 이벤트에 같이 실려야 나중에 그룹별 CTR 을 비교할 수 있다. */
public record Assignment(String experiment, String group, String algorithm, int bucket) {}
