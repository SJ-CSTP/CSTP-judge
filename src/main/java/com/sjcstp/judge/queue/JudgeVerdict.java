package com.sjcstp.judge.queue;

/** 채점이 끝난 상태. */
public enum JudgeVerdict {
    ACCEPTED,
    WRONG_ANSWER,
    COMPILE_ERROR,
    RUNTIME_ERROR,
    TIME_LIMIT_EXCEEDED,
    MEMORY_LIMIT_EXCEEDED,
    OUTPUT_LIMIT_EXCEEDED,
    /** 제출 코드가 아니라 채점 환경 문제. 점수를 매기지 않는다. */
    SYSTEM_ERROR
}
