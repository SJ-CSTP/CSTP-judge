package com.sjcstp.judge;

import com.sjcstp.judge.engine.DockerEngine;
import com.sjcstp.judge.engine.JudgeEngine;
import com.sjcstp.judge.worker.JobQueue;
import com.sjcstp.judge.worker.JudgeWorker;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
@EnableConfigurationProperties(JudgeProperties.class)
public class JudgeApplication {
    public static void main(String[] args) {
        SpringApplication.run(JudgeApplication.class, args);
    }

    @Bean(destroyMethod = "close")
    DockerEngine judgeEngine(JudgeProperties p) {
        return new DockerEngine(p.sandboxImage(), p.workerId());
    }

    @Bean(destroyMethod = "close")
    JobQueue jobQueue(JudgeProperties p) {
        return new JobQueue(p.redisHost(), p.redisPort(), p.redisPassword(), p.workerId());
    }

    @Bean(initMethod = "start", destroyMethod = "stop")
    JudgeWorker judgeWorker(JobQueue queue, JudgeEngine engine, JudgeProperties p) {
        return new JudgeWorker(queue, engine, p.workerId(), p.concurrency());
    }
}
