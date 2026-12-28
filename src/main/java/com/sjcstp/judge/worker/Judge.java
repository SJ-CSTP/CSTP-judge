package com.sjcstp.judge.worker;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sjcstp.judge.engine.JudgeEngine;
import com.sjcstp.judge.engine.JudgeEngine.Limits;
import com.sjcstp.judge.queue.JudgeEvent;
import com.sjcstp.judge.queue.JudgeEvent.CaseResult;
import com.sjcstp.judge.queue.JudgeJob;
import com.sjcstp.judge.queue.JudgeVerdict;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 작업 하나를 채점해 FINISHED 이벤트를 만든다. */
final class Judge {
    private static final Logger log = LoggerFactory.getLogger(Judge.class);

    static final int MAX_TEXT_BYTES = 4096;
    private static final int MAX_CODE_BYTES = 64 * 1024;
    private static final int MIN_OUTPUT_LIMIT = 1024 * 1024;

    private final JudgeEngine engine;
    private final String workerId;

    Judge(JudgeEngine engine, String workerId) {
        this.engine = engine;
        this.workerId = workerId;
    }

    JudgeEvent judge(JudgeJob job) throws InterruptedException {
        String problem = unsupported(job);
        if (problem != null) {
            log.warn("채점할 수 없는 작업 jobId={}: {}", job.jobId(), problem);
            return finished(job, JudgeVerdict.SYSTEM_ERROR, null, List.of());
        }
        try {
            var compiled = engine.compile(job.code());
            if (compiled.program() == null) {
                return finished(job, JudgeVerdict.COMPILE_ERROR,
                        Text.head(compiled.error(), MAX_TEXT_BYTES), List.of());
            }
            List<CaseResult> results = new ArrayList<>();
            for (var testCase : job.testCases()) {
                results.add(run(compiled.program(), testCase, job));
            }
            var verdict = results.stream().map(CaseResult::verdict)
                    .filter(v -> v != JudgeVerdict.ACCEPTED).findFirst().orElse(JudgeVerdict.ACCEPTED);
            return finished(job, verdict, null, results);
        } catch (RuntimeException e) {
            log.error("채점 환경 오류 jobId={}", job.jobId(), e);
            return finished(job, JudgeVerdict.SYSTEM_ERROR, null, List.of());
        }
    }

    private CaseResult run(byte[] program, JudgeJob.Case testCase, JudgeJob job) throws InterruptedException {
        // 정답이 아주 긴 문제도 통과할 수 있게 상한을 예상 출력에 맞춰 늘린다.
        int outputLimit = Math.max(MIN_OUTPUT_LIMIT, 2 * testCase.expectedOutput().getBytes(UTF_8).length);
        var execution = engine.run(program, testCase.input().getBytes(UTF_8),
                new Limits(job.timeLimitMs(), job.memoryLimitMb(), outputLimit));
        String output = new String(execution.output(), UTF_8);
        var verdict = switch (execution.status()) {
            case OK -> Text.sameOutput(output, testCase.expectedOutput())
                    ? JudgeVerdict.ACCEPTED : JudgeVerdict.WRONG_ANSWER;
            case RUNTIME_ERROR -> JudgeVerdict.RUNTIME_ERROR;
            case TIME_LIMIT -> JudgeVerdict.TIME_LIMIT_EXCEEDED;
            case MEMORY_LIMIT -> JudgeVerdict.MEMORY_LIMIT_EXCEEDED;
            case OUTPUT_LIMIT -> JudgeVerdict.OUTPUT_LIMIT_EXCEEDED;
        };
        return new CaseResult(testCase.testCaseId(), verdict, execution.timeMs(), execution.memoryKb(),
                Text.head(output, MAX_TEXT_BYTES));
    }

    private static String unsupported(JudgeJob job) {
        if (job.version() != JudgeJob.VERSION) {
            return "모르는 version";
        }
        if (!"C".equals(job.language())) {
            return "지원하지 않는 언어";
        }
        if (job.code() == null || job.code().getBytes(UTF_8).length > MAX_CODE_BYTES) {
            return "코드가 없거나 64KB 를 넘음";
        }
        if (job.timeLimitMs() < 100 || job.timeLimitMs() > 10_000
                || job.memoryLimitMb() < 16 || job.memoryLimitMb() > 512) {
            return "제한 값이 범위를 벗어남";
        }
        if (job.testCases() == null || job.testCases().isEmpty() || job.testCases().size() > 20
                || job.testCases().stream().anyMatch(c -> c == null || c.input() == null || c.expectedOutput() == null)) {
            return "테스트케이스가 잘못됨";
        }
        return null;
    }

    JudgeEvent started(JudgeJob job) {
        return new JudgeEvent(JudgeJob.VERSION, JudgeEvent.Type.STARTED, job.jobId(), job.submissionId(), workerId,
                null, null, List.of());
    }

    private JudgeEvent finished(JudgeJob job, JudgeVerdict verdict, String compileMessage, List<CaseResult> results) {
        return new JudgeEvent(JudgeJob.VERSION, JudgeEvent.Type.FINISHED, job.jobId(), job.submissionId(), workerId,
                verdict, compileMessage, results);
    }
}
