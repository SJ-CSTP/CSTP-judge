package com.sjcstp.judge.engine;

/** 코드를 격리해 컴파일하고 실행한다. 채점 환경 문제는 {@link EngineException} 으로 알린다. */
public interface JudgeEngine {

    /** 예전 실행이 비정상 종료되며 남긴 것을 치우고 채점할 준비를 한다. */
    void prepare();

    Compiled compile(String code) throws InterruptedException;

    Execution run(byte[] program, byte[] input, Limits limits) throws InterruptedException;

    /** 성공하면 program 만, 컴파일 오류면 error 만 있다. */
    record Compiled(byte[] program, String error) {}

    /** outputBytes 를 넘게 출력하면 멈춘다. */
    record Limits(int timeMs, int memoryMb, int outputBytes) {}

    /** timeMs, memoryKb 는 믿을 수 있게 재지 못했으면 null. */
    record Execution(Status status, byte[] output, Integer timeMs, Integer memoryKb) {}

    enum Status { OK, RUNTIME_ERROR, TIME_LIMIT, MEMORY_LIMIT, OUTPUT_LIMIT }
}
