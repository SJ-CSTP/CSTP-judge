package com.sjcstp.judge;

import java.net.InetAddress;
import java.net.UnknownHostException;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("judge")
public record JudgeProperties(
        String redisHost,
        int redisPort,
        String redisPassword,
        int concurrency,
        String workerId,
        String sandboxImage) {

    public JudgeProperties {
        if (concurrency < 1) {
            throw new IllegalArgumentException("JUDGE_CONCURRENCY 는 1 이상이어야 합니다.");
        }
        if (workerId == null || workerId.isBlank()) {
            workerId = hostName();
        }
    }

    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            throw new IllegalStateException("호스트 이름을 알 수 없습니다. JUDGE_WORKER_ID 를 지정하세요.", e);
        }
    }
}
