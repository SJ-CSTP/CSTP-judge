package com.sjcstp.judge.worker;

import com.sjcstp.judge.engine.JudgeEngine;
import com.sjcstp.judge.queue.JudgeJob;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.exceptions.JedisException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 큐에서 작업을 꺼내는 스레드 하나와 채점 스레드 여러 개. */
public class JudgeWorker {
    private static final Logger log = LoggerFactory.getLogger(JudgeWorker.class);

    // docker stop 의 기본값(10초)과 배포 설정(15초) 안에 끝낸다.
    private static final long DRAIN_SECONDS = 6;
    private static final long CANCEL_SECONDS = 2;
    private static final long RETRY_MS = 1000;

    private final JobQueue queue;
    private final JudgeEngine engine;
    private final Judge judge;
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final Semaphore slots;
    private final ExecutorService judges;
    private final Thread fetcher = new Thread(this::fetchLoop, "judge-fetcher");
    /** 이 프로세스가 맡은 작업. 처리 중 목록에 있는데 여기 없으면 주인 없는 작업이다. */
    private final List<String> held = new ArrayList<>();
    private volatile boolean stopping;

    public JudgeWorker(JobQueue queue, JudgeEngine engine, String workerId, int concurrency) {
        this.queue = queue;
        this.engine = engine;
        this.judge = new Judge(engine, workerId);
        this.slots = new Semaphore(concurrency);
        this.judges = Executors.newFixedThreadPool(concurrency, Thread.ofPlatform().name("judge-", 1).factory());
        log.info("채점 워커 workerId={}, 동시 처리 {}개", workerId, concurrency);
    }

    public void start() {
        fetcher.start();
    }

    /** 새 작업을 받지 않고, 진행 중인 것은 잠시 기다렸다가 남으면 큐로 되돌린다. */
    public void stop() throws InterruptedException {
        stopping = true;
        fetcher.interrupt();
        fetcher.join();
        judges.shutdown();
        if (!judges.awaitTermination(DRAIN_SECONDS, TimeUnit.SECONDS)) {
            judges.shutdownNow();
            judges.awaitTermination(CANCEL_SECONDS, TimeUnit.SECONDS);
        }
    }

    private void fetchLoop() {
        engine.prepare();
        while (!stopping) {
            boolean slot = false;
            try {
                slot = slots.tryAcquire(200, TimeUnit.MILLISECONDS);
                if (!slot) {
                    continue;
                }
                returnOrphans();
                String job = queue.take();
                if (job != null) {
                    hold(job);
                    slot = false;
                    judges.execute(() -> process(job));
                }
            } catch (JedisException e) {
                log.warn("Redis 오류. 다시 시도한다: {}", e.toString());
                pause();
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                log.error("작업을 꺼내는 중 오류", e);
                pause();
            } finally {
                if (slot) {
                    slots.release();
                }
            }
        }
    }

    /**
     * 지난 실행이 남긴 작업과, 꺼내는 순간 연결이 끊겨 받지 못한 작업을 큐로 되돌린다.
     * 작업을 맡는 것은 이 스레드뿐이라, 맡은 목록을 먼저 읽으면 진행 중인 작업을 잘못 되돌리지 않는다.
     */
    private void returnOrphans() {
        List<String> mine;
        synchronized (held) {
            mine = new ArrayList<>(held);
        }
        for (String job : queue.processing()) {
            if (!mine.remove(job)) {
                log.info("주인 없는 작업을 큐로 되돌린다.");
                queue.giveBack(job);
            }
        }
    }

    private void process(String raw) {
        try {
            JudgeJob job = parse(raw);
            if (job == null) {
                untilSent(() -> queue.discard(raw));
                return;
            }
            untilSent(() -> queue.publish(mapper.writeValueAsString(judge.started(job))));
            var event = mapper.writeValueAsString(judge.judge(job));
            untilSent(() -> queue.finish(raw, event));
        } catch (InterruptedException e) {
            giveBack(raw);
        } catch (RuntimeException e) {
            // 되돌리면 같은 오류를 반복하므로 지우고, API 의 시간 초과 재시도에 맡긴다.
            log.error("채점 처리 오류", e);
            discardQuietly(raw);
        } finally {
            release(raw);
            slots.release();
        }
    }

    /** 읽을 수 없으면 null. 어느 제출인지 알 수 있으면 채점 단계에서 SYSTEM_ERROR 로 끝낸다. */
    private JudgeJob parse(String raw) {
        try {
            JsonNode node = mapper.readTree(raw);
            String jobId = node.path("jobId").asString(null);
            JsonNode submissionId = node.path("submissionId");
            if (jobId == null || !submissionId.isIntegralNumber()) {
                log.error("작업에 jobId 나 submissionId 가 없어 버린다. 길이={}", raw.length());
                return null;
            }
            try {
                if (node.path("version").asInt(0) == JudgeJob.VERSION) {
                    return mapper.treeToValue(node, JudgeJob.class);
                }
            } catch (JacksonException e) {
                log.error("작업 형식이 잘못됨 jobId={}", jobId);
            }
            return new JudgeJob(0, jobId, submissionId.asLong(), null, null, 0, 0, null);
        } catch (JacksonException e) {
            // 예외 메시지에 본문이 들어갈 수 있어 남기지 않는다.
            log.error("작업 JSON 을 읽을 수 없어 버린다. 길이={}", raw.length());
            return null;
        }
    }

    /** Redis 가 돌아올 때까지 다시 보낸다. 종료 중이면 포기하고, 작업은 처리 중 목록에 남아 다음 시작 때 복구된다. */
    private void untilSent(Runnable command) throws InterruptedException {
        while (true) {
            try {
                command.run();
                return;
            } catch (JedisException e) {
                if (stopping) {
                    throw new InterruptedException();
                }
                log.warn("Redis 전송 실패. 다시 시도한다: {}", e.toString());
                Thread.sleep(RETRY_MS);
            }
        }
    }

    private void giveBack(String raw) {
        try {
            queue.giveBack(raw);
        } catch (JedisException e) {
            log.warn("작업을 되돌리지 못했다. 다음 시작 때 복구한다: {}", e.toString());
        }
    }

    private void discardQuietly(String raw) {
        try {
            queue.discard(raw);
        } catch (JedisException e) {
            log.warn("작업을 지우지 못했다: {}", e.toString());
        }
    }

    private void hold(String raw) {
        synchronized (held) {
            held.add(raw);
        }
    }

    private void release(String raw) {
        synchronized (held) {
            held.remove(raw);
        }
    }

    private void pause() {
        try {
            Thread.sleep(RETRY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
