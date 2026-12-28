package com.sjcstp.judge.worker;

import com.sjcstp.judge.queue.JudgeQueues;
import java.util.List;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.args.ListDirection;

/** 채점 큐. 연결이 끊기면 예외를 던지고 다음 호출에서 다시 연결한다. */
public class JobQueue implements AutoCloseable {
    /** 처리 중 목록에 아직 있을 때만, 다음에 바로 나가는 쪽으로 되돌린다. */
    private static final String GIVE_BACK =
            "if redis.call('LREM', KEYS[1], 1, ARGV[1]) > 0 then redis.call('RPUSH', KEYS[2], ARGV[1]) end";
    private static final double POLL_SECONDS = 1;

    private final JedisPooled redis;
    private final String processing;

    public JobQueue(String host, int port, String password, String workerId) {
        var config = DefaultJedisClientConfig.builder()
                .password(password == null || password.isBlank() ? null : password)
                .connectionTimeoutMillis(3000)
                .socketTimeoutMillis(5000)
                // 응답 없이 끊긴 연결에서 영원히 기다리지 않게 한다.
                .blockingSocketTimeoutMillis(5000)
                .build();
        this.redis = new JedisPooled(new HostAndPort(host, port), config);
        this.processing = JudgeQueues.jobsProcessing(workerId);
    }

    /** 작업이 없으면 1초 기다렸다가 null. */
    String take() {
        return redis.blmove(JudgeQueues.JOBS, processing, ListDirection.RIGHT, ListDirection.LEFT, POLL_SECONDS);
    }

    /** 처리 중 목록의 내용. 가장 오래된 작업이 마지막이다. */
    List<String> processing() {
        return redis.lrange(processing, 0, -1);
    }

    void giveBack(String job) {
        redis.eval(GIVE_BACK, List.of(processing, JudgeQueues.JOBS), List.of(job));
    }

    void publish(String event) {
        redis.lpush(JudgeQueues.EVENTS, event);
    }

    /** 결과 전송과 완료 처리를 한 번에 해서 그 사이에 죽어도 결과나 작업이 사라지지 않게 한다. */
    void finish(String job, String event) {
        try (var tx = redis.multi()) {
            tx.lpush(JudgeQueues.EVENTS, event);
            tx.lrem(processing, 1, job);
            tx.exec();
        }
    }

    void discard(String job) {
        redis.lrem(processing, 1, job);
    }

    @Override
    public void close() {
        redis.close();
    }
}
