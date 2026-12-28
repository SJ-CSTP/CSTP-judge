package com.sjcstp.judge.worker;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.sjcstp.judge.engine.EngineException;
import com.sjcstp.judge.engine.JudgeEngine.Compiled;
import com.sjcstp.judge.engine.JudgeEngine.Execution;
import com.sjcstp.judge.engine.JudgeEngine.Status;
import com.sjcstp.judge.queue.JudgeEvent.CaseResult;
import com.sjcstp.judge.queue.JudgeJob;
import com.sjcstp.judge.queue.JudgeVerdict;
import java.util.List;
import org.junit.jupiter.api.Test;

class JudgeTest {
    private final FakeEngine engine = new FakeEngine();
    private final Judge judge = new Judge(engine, "w1");

    private static JudgeJob job(JudgeJob.Case... cases) {
        return new JudgeJob(1, "j", 7, "C", "code", 1000, 64, List.of(cases));
    }

    private static JudgeJob.Case echo(long id, String expected) {
        return new JudgeJob.Case(id, "in" + id, expected);
    }

    @Test
    void 모든_케이스를_순서대로_실행하고_첫_실패를_전체_결과로_한다() throws Exception {
        engine.run = input -> switch (input) {
            case "in2" -> new Execution(Status.TIME_LIMIT, new byte[0], 1001, null);
            case "in3" -> new Execution(Status.RUNTIME_ERROR, new byte[0], 1, 900);
            default -> new Execution(Status.OK, input.getBytes(UTF_8), 1, 900);
        };
        var event = judge.judge(job(echo(1, "in1\n"), echo(2, "x"), echo(3, "x"), echo(4, "x")));
        assertThat(event.verdict()).isEqualTo(JudgeVerdict.TIME_LIMIT_EXCEEDED);
        assertThat(event.results()).extracting(CaseResult::testCaseId).containsExactly(1L, 2L, 3L, 4L);
        assertThat(event.results()).extracting(CaseResult::verdict).containsExactly(JudgeVerdict.ACCEPTED,
                JudgeVerdict.TIME_LIMIT_EXCEEDED, JudgeVerdict.RUNTIME_ERROR, JudgeVerdict.WRONG_ANSWER);
    }

    @Test
    void 환경_문제는_결과_없이_SYSTEM_ERROR_다() throws Exception {
        engine.run = input -> {
            throw new EngineException("docker down");
        };
        var event = judge.judge(job(echo(1, "in1")));
        assertThat(event.verdict()).isEqualTo(JudgeVerdict.SYSTEM_ERROR);
        assertThat(event.results()).isEmpty();
    }

    @Test
    void 메시지와_출력은_4KB_까지다() throws Exception {
        engine.run = input -> new Execution(Status.OK, "가".repeat(3000).getBytes(UTF_8), 1, null);
        assertThat(judge.judge(job(echo(1, "x"))).results().getFirst().actualOutput().getBytes(UTF_8))
                .hasSizeBetween(4090, 4096);

        engine.compiled = new Compiled(null, "나".repeat(3000));
        var event = judge.judge(job(echo(1, "x")));
        assertThat(event.verdict()).isEqualTo(JudgeVerdict.COMPILE_ERROR);
        assertThat(event.results()).isEmpty();
        assertThat(event.compileMessage().getBytes(UTF_8)).hasSizeBetween(4090, 4096);
    }

    @Test
    void 계약을_벗어난_작업은_실행하지_않고_SYSTEM_ERROR_다() throws Exception {
        var c = List.of(echo(1, "x"));
        for (var bad : List.of(
                new JudgeJob(2, "j", 7, "C", "code", 1000, 64, c),
                new JudgeJob(1, "j", 7, "PYTHON", "code", 1000, 64, c),
                new JudgeJob(1, "j", 7, "C", "x".repeat(65 * 1024), 1000, 64, c),
                new JudgeJob(1, "j", 7, "C", "code", 60_000, 64, c),
                new JudgeJob(1, "j", 7, "C", "code", 1000, 4096, c),
                new JudgeJob(1, "j", 7, "C", "code", 1000, 64, List.of()))) {
            assertThat(judge.judge(bad).verdict()).isEqualTo(JudgeVerdict.SYSTEM_ERROR);
        }
        assertThat(engine.compiles).hasValue(0);
    }
}
