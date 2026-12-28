package com.sjcstp.judge.worker;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.sjcstp.judge.engine.JudgeEngine.Execution;
import com.sjcstp.judge.engine.JudgeEngine.Status;
import com.sjcstp.judge.queue.JudgeEvent;
import com.sjcstp.judge.queue.JudgeJob;
import com.sjcstp.judge.queue.JudgeQueues;
import com.sjcstp.judge.queue.JudgeVerdict;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Protocol.Command;
import tools.jackson.databind.json.JsonMapper;

class JudgeWorkerTest {
    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withLabel("cstp-judge", "test-redis")
            .withCommand("redis-server", "--requirepass", "test-only")
            .withExposedPorts(6379);
    private static final String PROCESSING = JudgeQueues.jobsProcessing("w1");

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final FakeEngine engine = new FakeEngine();
    private JobQueue queue;
    private JudgeWorker worker;
    private Jedis redis;

    @BeforeAll
    static void startRedis() {
        REDIS.start();
    }

    @AfterAll
    static void stopRedis() {
        REDIS.stop();
    }

    @BeforeEach
    void connect() {
        redis = new Jedis(REDIS.getHost(), REDIS.getMappedPort(6379));
        redis.auth("test-only");
        redis.flushAll();
        queue = new JobQueue(REDIS.getHost(), REDIS.getMappedPort(6379), "test-only", "w1");
        worker = new JudgeWorker(queue, engine, "w1", 2);
    }

    @AfterEach
    void disconnect() throws Exception {
        worker.stop();
        queue.close();
        redis.close();
    }

    private String job(String id) {
        return mapper.writeValueAsString(new JudgeJob(1, id, 1, "C", "code", 1000, 64,
                List.of(new JudgeJob.Case(1, id, id))));
    }

    /** 오래된 것부터. */
    private List<JudgeEvent> events() {
        return redis.lrange(JudgeQueues.EVENTS, 0, -1).reversed().stream()
                .map(e -> mapper.readValue(e, JudgeEvent.class)).toList();
    }

    private List<String> finished() {
        return events().stream().filter(e -> e.type() == JudgeEvent.Type.FINISHED).map(JudgeEvent::jobId).toList();
    }

    private void awaitFinished(int count) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(finished()).hasSize(count));
    }

    @Test
    void 시작과_끝을_알리고_처리_중_목록에서_지운다() {
        redis.lpush(JudgeQueues.JOBS, job("a"));
        worker.start();
        awaitFinished(1);
        assertThat(events()).extracting(JudgeEvent::type)
                .containsExactly(JudgeEvent.Type.STARTED, JudgeEvent.Type.FINISHED);
        assertThat(events().getLast().verdict()).isEqualTo(JudgeVerdict.ACCEPTED);
        assertThat(events()).allMatch(e -> e.workerId().equals("w1") && e.version() == 1);
        assertThat(redis.exists(PROCESSING)).isFalse();
    }

    @Test
    void 정한_수만큼만_동시에_처리한다() {
        var running = new AtomicInteger();
        var max = new AtomicInteger();
        engine.run = input -> {
            max.accumulateAndGet(running.incrementAndGet(), Math::max);
            Thread.sleep(200);
            running.decrementAndGet();
            return new Execution(Status.OK, input.getBytes(UTF_8), 1, null);
        };
        for (int i = 0; i < 6; i++) {
            redis.lpush(JudgeQueues.JOBS, job("j" + i));
        }
        worker.start();
        awaitFinished(6);
        assertThat(max).hasValue(2);
    }

    @Test
    void 지난_실행이_남긴_작업을_먼저_처리하고_다른_워커의_것은_두고_본다() {
        redis.lpush(PROCESSING, job("old1"), job("old2"));
        redis.lpush(JudgeQueues.jobsProcessing("w2"), job("other"));
        redis.lpush(JudgeQueues.JOBS, job("new"));
        worker.start();
        awaitFinished(3);
        assertThat(events().stream().filter(e -> e.type() == JudgeEvent.Type.STARTED).map(JudgeEvent::jobId).limit(2))
                .containsExactlyInAnyOrder("old1", "old2");
        assertThat(redis.llen(JudgeQueues.jobsProcessing("w2"))).isEqualTo(1);
    }

    @Test
    void 종료하면_진행_중인_작업을_끝내고_새_작업은_받지_않는다() throws Exception {
        var started = new CountDownLatch(2);
        engine.run = input -> {
            started.countDown();
            Thread.sleep(1000);
            return new Execution(Status.OK, input.getBytes(UTF_8), 1, null);
        };
        redis.lpush(JudgeQueues.JOBS, job("a"), job("b"), job("c"));
        worker.start();
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        worker.stop();
        assertThat(finished()).containsExactlyInAnyOrder("a", "b");
        assertThat(redis.lrange(JudgeQueues.JOBS, 0, -1)).containsExactly(job("c"));
        assertThat(redis.exists(PROCESSING)).isFalse();
    }

    @Test
    void 종료할_때_오래_걸리는_작업은_큐로_되돌린다() throws Exception {
        var started = new CountDownLatch(1);
        engine.run = input -> {
            started.countDown();
            Thread.sleep(60_000);
            return null;
        };
        redis.lpush(JudgeQueues.JOBS, job("slow"));
        worker.start();
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        long begin = System.nanoTime();
        worker.stop();
        assertThat(Duration.ofNanos(System.nanoTime() - begin)).isLessThan(Duration.ofSeconds(10));
        assertThat(finished()).isEmpty();
        assertThat(redis.lrange(JudgeQueues.JOBS, 0, -1)).containsExactly(job("slow"));
        assertThat(redis.exists(PROCESSING)).isFalse();
    }

    @Test
    void 연결이_끊겨도_다시_연결해_계속한다() {
        worker.start();
        for (int i = 0; i < 3; i++) {
            redis.sendCommand(Command.CLIENT, "KILL", "TYPE", "normal", "SKIPME", "yes");
            redis.lpush(JudgeQueues.JOBS, job("k" + i));
            awaitFinished(i + 1);
        }
    }

    @Test
    void 채점_중에_Redis_가_멈춰도_결과가_사라지지_않는다() throws Exception {
        var docker = DockerClientFactory.instance().client();
        var started = new CountDownLatch(1);
        var paused = new CountDownLatch(1);
        engine.run = input -> {
            started.countDown();
            paused.await();
            return new Execution(Status.OK, input.getBytes(UTF_8), 1, null);
        };
        redis.lpush(JudgeQueues.JOBS, job("a"));
        worker.start();
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            paused.countDown();
            Thread.sleep(7000);
        } finally {
            docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(finished()).contains("a"));
        await().untilAsserted(() -> assertThat(redis.exists(PROCESSING)).isFalse());
    }

    @Test
    void 꺼내는_순간_끊겨_주인을_잃은_작업도_되찾는다() {
        worker.start();
        redis.lpush(PROCESSING, job("lost"));
        awaitFinished(1);
        assertThat(finished()).containsExactly("lost");
    }

    @Test
    void 읽을_수_없는_작업은_버리고_모르는_버전은_SYSTEM_ERROR_로_끝낸다() {
        redis.lpush(JudgeQueues.JOBS, "{broken", "[]", "{\"version\":1}",
                "{\"version\":9,\"jobId\":\"future\",\"submissionId\":3,\"files\":[]}",
                "{\"version\":1,\"jobId\":\"bad\",\"submissionId\":4,\"testCases\":\"x\"}");
        worker.start();
        awaitFinished(2);
        await().untilAsserted(() -> assertThat(redis.exists(PROCESSING, JudgeQueues.JOBS)).isZero());
        assertThat(events()).filteredOn(e -> e.type() == JudgeEvent.Type.FINISHED)
                .allMatch(e -> e.verdict() == JudgeVerdict.SYSTEM_ERROR)
                .extracting(JudgeEvent::submissionId).containsExactlyInAnyOrder(3L, 4L);
    }
}
