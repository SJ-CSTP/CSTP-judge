package com.sjcstp.judge.queue;

/** Redis 키. 계약 원본은 CSTP-docs/tech/api/judge-queue.md 이다. */
public final class JudgeQueues {
    public static final String JOBS = "judge:jobs";
    public static final String EVENTS = "judge:events";
    public static final String EVENTS_PROCESSING = "judge:events:processing";

    public static String jobsProcessing(String workerId) {
        return "judge:jobs:processing:" + workerId;
    }

    private JudgeQueues() {}
}
