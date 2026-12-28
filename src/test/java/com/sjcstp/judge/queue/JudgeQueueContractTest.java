package com.sjcstp.judge.queue;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** 예시 JSON 은 CSTP-docs/tech/api/judge-queue 의 복사본이다. 두 레포가 같은 예시로 확인한다. */
class JudgeQueueContractTest {
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void 채점_요청_예시를_읽었다가_다시_쓰면_같다() {
        sameAfterRoundTrip("job", JudgeJob.class);
    }

    @Test
    void 채점_이벤트_예시를_읽었다가_다시_쓰면_같다() {
        sameAfterRoundTrip("event-started", JudgeEvent.class);
        sameAfterRoundTrip("event-finished", JudgeEvent.class);
        sameAfterRoundTrip("event-compile-error", JudgeEvent.class);
    }

    private void sameAfterRoundTrip(String file, Class<?> type) {
        var tree = mapper.readTree(getClass().getResourceAsStream("/judge-queue/" + file + ".json"));
        assertThat(mapper.readTree(mapper.writeValueAsString(mapper.treeToValue(tree, type)))).isEqualTo(tree);
    }
}
