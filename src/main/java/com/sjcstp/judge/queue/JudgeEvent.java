package com.sjcstp.judge.queue;

import java.util.List;

/** 채점 진행 알림. 계약 원본은 CSTP-docs/tech/api/judge-queue.md 이다. */
public record JudgeEvent(
        int version,
        Type type,
        String jobId,
        long submissionId,
        String workerId,
        JudgeVerdict verdict,
        String compileMessage,
        List<CaseResult> results) {

    public enum Type { STARTED, FINISHED }

    public record CaseResult(
            long testCaseId, JudgeVerdict verdict, Integer timeMs, Integer memoryKb, String actualOutput) {}
}
