package com.sjcstp.judge.engine;

/** 제출 코드가 아니라 채점 환경의 문제. */
public class EngineException extends RuntimeException {
    public EngineException(String message) {
        super(message);
    }

    public EngineException(String message, Throwable cause) {
        super(message, cause);
    }
}
