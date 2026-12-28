package com.sjcstp.judge.queue;

import java.util.List;

/** 채점 요청. 계약 원본은 CSTP-docs/tech/api/judge-queue.md 이다. */
public record JudgeJob(
        int version,
        String jobId,
        long submissionId,
        String language,
        String code,
        int timeLimitMs,
        int memoryLimitMb,
        List<Case> testCases) {

    public static final int VERSION = 1;

    public record Case(long testCaseId, String input, String expectedOutput) {}
}
