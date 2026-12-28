package com.sjcstp.judge.worker;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sjcstp.judge.engine.JudgeEngine;
import java.util.concurrent.atomic.AtomicInteger;

/** 입력을 그대로 출력하는 엔진. */
final class FakeEngine implements JudgeEngine {
    interface Run {
        Execution apply(String input) throws InterruptedException;
    }

    final AtomicInteger compiles = new AtomicInteger();
    volatile Compiled compiled = new Compiled(new byte[] {1}, null);
    volatile Run run = input -> new Execution(Status.OK, input.getBytes(UTF_8), 1, null);

    @Override
    public void prepare() {}

    @Override
    public Compiled compile(String code) {
        compiles.incrementAndGet();
        return compiled;
    }

    @Override
    public Execution run(byte[] program, byte[] input, Limits limits) throws InterruptedException {
        return run.apply(new String(input, UTF_8));
    }
}
