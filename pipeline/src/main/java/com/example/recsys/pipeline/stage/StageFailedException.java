package com.example.recsys.pipeline.stage;

/** 버그가 아닌 "정책상 실패"(예: 품질 게이트 미달). 종료 코드 3 으로 끝난다. */
public class StageFailedException extends RuntimeException {
    public StageFailedException(String message) {
        super(message);
    }

    public int exitCode() {
        return 3;
    }
}
