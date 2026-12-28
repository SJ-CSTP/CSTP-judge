package com.sjcstp.judge.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.sjcstp.judge.engine.DockerEngine;
import com.sjcstp.judge.queue.JudgeJob;
import com.sjcstp.judge.queue.JudgeVerdict;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.json.JsonMapper;

/** 예제 문제의 정답 코드가 실제 채점에서 통과하는지 확인한다. */
class SamplesTest {
    record Sample(String title, String description, int maxScore, int timeLimitMs, int memoryLimitMb,
            List<Case> testCases, String solution) {}

    record Case(String input, String expectedOutput, boolean hidden) {}

    static List<Path> samples() throws Exception {
        try (Stream<Path> files = Files.list(Path.of("samples/c"))) {
            return files.sorted().toList();
        }
    }

    private final Judge judge = new Judge(new DockerEngine("cstp-judge-sandbox:test", "samples-test"), "samples-test");

    @Test
    void 예제는_12개다() throws Exception {
        assertThat(samples()).hasSize(12).allMatch(p -> p.getFileName().toString().matches("\\d\\d-[a-z-]+\\.json"));
    }

    @ParameterizedTest
    @MethodSource("samples")
    void 정답_코드가_통과한다(Path file) throws Exception {
        var s = JsonMapper.builder().build().readValue(file.toFile(), Sample.class);
        assertThat(s.title()).isNotBlank();
        assertThat(s.description()).isNotBlank();
        assertThat(s.testCases()).hasSizeBetween(3, 10).anyMatch(Case::hidden).anyMatch(c -> !c.hidden());

        List<JudgeJob.Case> cases = new ArrayList<>();
        s.testCases().forEach(c -> cases.add(new JudgeJob.Case(cases.size() + 1, c.input(), c.expectedOutput())));
        var event = judge.judge(new JudgeJob(1, file.toString(), 1, "C", s.solution(), s.timeLimitMs(),
                s.memoryLimitMb(), cases));

        assertThat(event.verdict()).as("%s", event).isEqualTo(JudgeVerdict.ACCEPTED);
        assertThat(event.results()).hasSameSizeAs(cases);
    }
}
