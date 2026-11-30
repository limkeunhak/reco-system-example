package com.example.recsys.pipeline.support;

import org.springframework.jdbc.core.JdbcTemplate;

/** 아주 단순한 SQL 스크립트 실행기. "--" 주석을 지우고 ';' 로 나눠 순서대로 실행한다 (문자열 안의 ';' 는 쓰지 않는다는 전제). */
public final class SqlScripts {
    private SqlScripts() {}

    public static int execute(JdbcTemplate jdbc, String script) {
        StringBuilder cleaned = new StringBuilder();
        for (String line : script.split("\n")) {
            int idx = line.indexOf("--");
            cleaned.append(idx >= 0 ? line.substring(0, idx) : line).append('\n');
        }
        int n = 0;
        for (String stmt : cleaned.toString().split(";")) {
            if (stmt.isBlank()) continue;
            jdbc.execute(stmt.trim());
            n++;
        }
        return n;
    }
}
