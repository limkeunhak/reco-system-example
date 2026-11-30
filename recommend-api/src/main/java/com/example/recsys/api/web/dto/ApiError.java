package com.example.recsys.api.web.dto;

import java.time.Instant;
import java.util.List;

/** 모든 에러는 이 형태로 나간다. 클라이언트는 code 로 분기하고, requestId 로 서버 로그를 찾는다. */
public record ApiError(String code, String message, String requestId, Instant timestamp, List<String> details) {}
