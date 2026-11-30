package com.example.recsys.pipeline.stage;

/** 파이프라인의 한 단계. run() 은 로그에 찍을 한 줄 요약(건수 등)을 돌려준다. */
public interface Stage {
    String name();

    String run() throws Exception;
}
