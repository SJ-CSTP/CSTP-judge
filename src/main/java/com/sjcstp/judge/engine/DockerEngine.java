package com.sjcstp.judge.engine;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.LogConfig;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.api.model.Ulimit;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.zerodep.ZerodepDockerHttpClient;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 컴파일과 케이스마다 새 컨테이너를 쓰는 엔진. 워커도 컨테이너에서 돌아 호스트 경로를 공유할 수 없으므로
 * 코드와 입력은 stdin 으로 넣는다. 실행 결과는 sandbox/box.c 가 튜티가 쓸 수 없는 stderr 로 알려 준다.
 */
public final class DockerEngine implements JudgeEngine, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(DockerEngine.class);

    static final String LABEL = "cstp-judge";
    static final String WORKER_LABEL = "cstp-judge.worker";

    private static final long MB = 1024 * 1024;
    private static final int COMPILE_TIME_MS = 10_000;
    private static final long COMPILE_MEMORY = 512 * MB;
    private static final int COMPILE_TMPFS_MB = 64;
    private static final int MAX_PROGRAM_BYTES = (int) (16 * MB);
    private static final int RUN_TMPFS_MB = 16;
    private static final int PIDS = 64;
    /** 컨테이너 기동과 실행기 몫. 튜티의 사용량은 실행기가 잰 값으로 다시 확인한다. */
    private static final long MEMORY_OVERHEAD = 16 * MB;
    /** 컨테이너가 떠서 코드를 받을 때까지. 넘으면 환경 문제로 본다. */
    private static final Duration STARTUP = Duration.ofSeconds(30);
    /** 실행기가 스스로 시간 초과를 처리하지 못했을 때 워커가 강제 종료하기까지의 여유. */
    private static final Duration KILL_GRACE = Duration.ofSeconds(2);

    // 메시지는 실패했을 때만 내보내, 성공했을 때 stdout 에 실행 파일만 있게 한다.
    // 작업 폴더가 가득 차서 실패할 수 있으므로 메시지를 파일에 쓰지 않는다.
    private static final String COMPILE = """
            message=$(gcc -std=gnu17 -O2 -w -static -fdiagnostics-color=never -o main main.c -lm 2>&1) && exec cat main
            printf %s "$message" | head -c 65536
            exit 1""";
    private static final String KNOWN_GOOD = "#include <stdio.h>\nint main(void) { return puts(\"ok\") < 0; }\n";

    private final String image;
    private final String workerId;
    private final String seccomp;
    private final DockerClient docker;
    private volatile boolean compilerVerified;

    public DockerEngine(String image, String workerId) {
        this.image = image;
        this.workerId = workerId;
        this.seccomp = readSeccomp();
        var config = DefaultDockerClientConfig.createDefaultConfigBuilder().withApiVersion("1.44").build();
        this.docker = DockerClientImpl.getInstance(config, new ZerodepDockerHttpClient.Builder()
                .dockerHost(config.getDockerHost())
                .sslConfig(config.getSSLConfig())
                .connectionTimeout(Duration.ofSeconds(10))
                .responseTimeout(Duration.ofSeconds(60))
                .build());
    }

    @Override
    public void prepare() {
        try {
            List<Container> leftovers = docker.listContainersCmd()
                    .withShowAll(true)
                    .withLabelFilter(Map.of(LABEL, "sandbox", WORKER_LABEL, workerId))
                    .exec();
            leftovers.forEach(c -> remove(c.getId()));
            pullIfMissing();
        } catch (RuntimeException e) {
            log.error("Docker 준비 실패. 고쳐질 때까지 채점은 SYSTEM_ERROR 가 된다.", e);
        }
    }

    private void pullIfMissing() {
        try {
            docker.inspectImageCmd(image).exec();
        } catch (NotFoundException e) {
            log.info("샌드박스 이미지를 받는다: {}", image);
            try {
                docker.pullImageCmd(image).start().awaitCompletion(5, TimeUnit.MINUTES);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public Compiled compile(String code) throws InterruptedException {
        Compiled compiled = tryCompile(code);
        if (compiled.program() != null) {
            compilerVerified = true;
        } else if (!compilerVerified) {
            // 컴파일러가 망가진 것을 튜티의 컴파일 오류로 돌리지 않는다.
            Compiled check = tryCompile(KNOWN_GOOD);
            if (check.program() == null) {
                throw new EngineException("컴파일러가 동작하지 않습니다: " + check.error());
            }
            compilerVerified = true;
        }
        return compiled;
    }

    private Compiled tryCompile(String code) throws InterruptedException {
        Outcome o = execute("main.c", code.getBytes(UTF_8), new byte[0], COMPILE_TIME_MS, COMPILE_MEMORY,
                COMPILE_TMPFS_MB, MAX_PROGRAM_BYTES, "sh", "-c", COMPILE);
        if (o.outputExceeded) {
            return new Compiled(null, "실행 파일이 너무 큽니다.");
        }
        if (o.timedOut) {
            return new Compiled(null, "컴파일이 10초 안에 끝나지 않았습니다.");
        }
        if (o.oom) {
            return new Compiled(null, "컴파일에 메모리를 너무 많이 썼습니다.");
        }
        if (o.success) {
            return new Compiled(o.output, null);
        }
        String message = CompileMessage.withoutPaths(new String(o.output, UTF_8));
        return new Compiled(null, message.isBlank() ? "컴파일하지 못했습니다." : message);
    }

    @Override
    public Execution run(byte[] program, byte[] input, Limits limits) throws InterruptedException {
        // tmpfs 에 두는 실행 파일과 입력도 컨테이너 메모리로 세므로 그만큼 더 준다.
        long memory = limits.memoryMb() * MB + MEMORY_OVERHEAD + program.length + input.length;
        int tmpfsMb = RUN_TMPFS_MB + (int) ((program.length + input.length) / MB) + 1;
        Outcome o = execute("main", program, input, limits.timeMs(), memory, tmpfsMb, limits.outputBytes(), "./main");
        Status status;
        if (o.outputExceeded) {
            status = Status.OUTPUT_LIMIT;
        } else if (o.oom || (o.memoryKb != null && o.memoryKb > limits.memoryMb() * 1024L)) {
            status = Status.MEMORY_LIMIT;
        } else if (o.timedOut) {
            status = Status.TIME_LIMIT;
        } else {
            status = o.success ? Status.OK : Status.RUNTIME_ERROR;
        }
        return new Execution(status, o.output, o.timeMs, o.memoryKb);
    }

    private static final class Outcome {
        byte[] output;
        boolean outputExceeded;
        boolean timedOut;
        boolean oom;
        boolean success;
        Integer timeMs;
        Integer memoryKb;
    }

    private Outcome execute(String fileName, byte[] file, byte[] input, int timeMs, long memory, int tmpfsMb,
            int outputLimit, String... command) throws InterruptedException {
        List<String> args = new ArrayList<>(List.of(
                String.valueOf(timeMs), String.valueOf(file.length), String.valueOf(input.length), fileName));
        args.addAll(List.of(command));
        // 만들다가 응답을 못 받아도 지울 수 있게 이름을 먼저 정한다.
        String name = "cstp-judge-" + UUID.randomUUID();
        try {
            docker.createContainerCmd(image)
                    .withName(name)
                    .withLabels(Map.of(LABEL, "sandbox", WORKER_LABEL, workerId))
                    .withHostName("judge")
                    .withUser("10001:10001")
                    .withWorkingDir("/box")
                    .withEnv("LC_ALL=C.UTF-8", "TMPDIR=/box", "HOME=/box")
                    .withCmd(args)
                    .withNetworkDisabled(true)
                    .withStdinOpen(true)
                    .withStdInOnce(true)
                    .withAttachStdin(true)
                    .withAttachStdout(true)
                    .withAttachStderr(true)
                    .withHostConfig(hostConfig(memory, tmpfsMb))
                    .exec();
            return attachAndRun(name, new SequenceInputStream(
                    new ByteArrayInputStream(file), new ByteArrayInputStream(input)), timeMs, outputLimit);
        } catch (EngineException e) {
            throw e;
        } catch (RuntimeException e) {
            // docker-java 는 API 오류, 연결 실패, 인터럽트를 여러 RuntimeException 으로 던진다.
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            throw new EngineException("Docker 오류", e);
        } finally {
            boolean interrupted = Thread.interrupted();
            try {
                remove(name);
            } catch (RuntimeException e) {
                log.warn("컨테이너를 지우지 못했다: {}", name, e);
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private HostConfig hostConfig(long memory, int tmpfsMb) {
        return HostConfig.newHostConfig()
                .withNetworkMode("none")
                .withIpcMode("none")
                .withReadonlyRootfs(true)
                .withTmpFs(Map.of("/box",
                        "rw,exec,nosuid,nodev,mode=0700,uid=10001,gid=10001,nr_inodes=4096,size=" + tmpfsMb + "m"))
                .withMemory(memory)
                .withMemorySwap(memory)
                .withNanoCPUs(1_000_000_000L)
                .withPidsLimit((long) PIDS)
                .withCapDrop(Capability.ALL)
                .withSecurityOpts(List.of("no-new-privileges", "seccomp=" + seccomp))
                .withUlimits(new Ulimit[] {
                    new Ulimit("core", 0L, 0L),
                    new Ulimit("nofile", 256L, 256L),
                    new Ulimit("stack", 8 * MB, 8 * MB)
                })
                // 출력 폭주가 호스트 디스크의 로그로 쌓이지 않게 한다.
                .withLogConfig(new LogConfig(LogConfig.LoggingType.NONE));
    }

    private Outcome attachAndRun(String name, InputStream stdin, int timeMs, int outputLimit)
            throws InterruptedException {
        try (var streams = new Streams(outputLimit)) {
            docker.attachContainerCmd(name)
                    .withStdIn(stdin).withStdOut(true).withStdErr(true).withFollowStream(true)
                    .exec(streams);
            if (!streams.awaitStarted(STARTUP.toSeconds(), TimeUnit.SECONDS)) {
                throw new EngineException("컨테이너에 연결하지 못했습니다.");
            }
            docker.startContainerCmd(name).exec();

            boolean killed = false;
            if (!streams.awaitRunning(STARTUP)) {
                throw new EngineException("컨테이너가 시간 안에 시작되지 않았습니다.");
            }
            if (!streams.awaitEnd(Duration.ofMillis(timeMs).plus(KILL_GRACE))) {
                killed = true;
                docker.killContainerCmd(name).exec();
                streams.awaitEnd(STARTUP);
            }
            return outcome(name, streams, killed);
        }
    }

    private Outcome outcome(String name, Streams streams, boolean killed) throws InterruptedException {
        Outcome o = new Outcome();
        o.output = streams.output();
        o.outputExceeded = streams.exceeded();
        if (o.outputExceeded) {
            return o;
        }
        String[] report = streams.report();
        if (!streams.started() && !(report.length > 0 && report[0].equals("X"))) {
            throw new EngineException("실행기가 시작하지 못했습니다.");
        }
        if (report.length > 0 && report[0].equals("X")) {
            throw new EngineException("실행기 오류: " + String.join(" ", report));
        }
        if (report.length == 4 && report[0].equals("T")) {
            o.timedOut = true;
            measure(o, report[1], report[2], report[3]);
        } else if (report.length == 6 && report[0].equals("E")) {
            o.success = report[1].equals("exit") && report[2].equals("0");
            measure(o, report[3], report[4], report[5]);
        } else if (killed) {
            o.timedOut = true;
        }
        if (o.timeMs == null) {
            // 실행기까지 죽었다. 메모리 때문인지는 Docker 만 안다.
            o.oom = oomKilled(name);
            if (!o.oom && !o.timedOut) {
                throw new EngineException("실행기가 결과 없이 끝났습니다.");
            }
        }
        return o;
    }

    private static void measure(Outcome o, String micros, String kb, String oomKills) {
        o.timeMs = (int) (Long.parseLong(micros) / 1000);
        // 커널이 CPU 별로 모아 세므로 1MB 남짓한 작은 프로그램은 0 으로 나올 수 있다. 그때는 모르는 값으로 둔다.
        o.memoryKb = kb.equals("0") ? null : Integer.valueOf(kb);
        o.oom = !oomKills.equals("0");
    }

    /** OOM 알림은 종료 알림보다 조금 늦을 수 있다. */
    private boolean oomKilled(String name) throws InterruptedException {
        for (int i = 0; i < 10; i++) {
            if (Boolean.TRUE.equals(docker.inspectContainerCmd(name).exec().getState().getOOMKilled())) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    private void remove(String id) {
        try {
            docker.removeContainerCmd(id).withForce(true).withRemoveVolumes(true).exec();
        } catch (NotFoundException e) {
            // 이미 없다.
        }
    }

    @Override
    public void close() {
        try {
            docker.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String readSeccomp() {
        try (InputStream in = DockerEngine.class.getResourceAsStream("/seccomp.json")) {
            return new String(in.readAllBytes(), UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 컨테이너의 출력. 상한을 넘으면 더 모으지 않고 끝난 것으로 알린다. */
    private static final class Streams extends ResultCallback.Adapter<Frame> {
        private static final int MAX_REPORT = 1024;

        private final int outputLimit;
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private final ByteArrayOutputStream report = new ByteArrayOutputStream();
        private boolean running;
        private boolean ended;
        private boolean exceeded;
        private Throwable error;

        Streams(int outputLimit) {
            this.outputLimit = outputLimit;
        }

        @Override
        public void close() {
            try {
                super.close();
            } catch (IOException e) {
                log.debug("출력 연결을 닫는 중 오류", e);
            }
        }

        @Override
        public synchronized void onNext(Frame frame) {
            byte[] bytes = frame.getPayload();
            if (exceeded) {
                return;
            }
            if (frame.getStreamType() == StreamType.STDERR) {
                report.write(bytes, 0, Math.min(bytes.length, MAX_REPORT - report.size()));
                running = true;
            } else {
                int room = outputLimit - output.size();
                output.write(bytes, 0, Math.min(bytes.length, room));
                exceeded = bytes.length > room;
            }
            notifyAll();
        }

        @Override
        public void onError(Throwable throwable) {
            synchronized (this) {
                error = throwable;
                notifyAll();
            }
            super.onError(throwable);
        }

        @Override
        public void onComplete() {
            synchronized (this) {
                ended = true;
                notifyAll();
            }
            super.onComplete();
        }

        synchronized boolean awaitRunning(Duration limit) throws InterruptedException {
            return await(limit, true);
        }

        synchronized boolean awaitEnd(Duration limit) throws InterruptedException {
            return await(limit, false);
        }

        private boolean await(Duration limit, boolean orRunning) throws InterruptedException {
            long deadline = System.nanoTime() + limit.toNanos();
            while (!(ended || exceeded || (orRunning && running))) {
                if (error != null) {
                    throw new EngineException("컨테이너 출력을 읽지 못했습니다.", error);
                }
                long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (left <= 0) {
                    return false;
                }
                wait(left);
            }
            return true;
        }

        synchronized byte[] output() {
            return output.toByteArray();
        }

        synchronized boolean exceeded() {
            return exceeded;
        }

        synchronized boolean started() {
            return report.toString(US_ASCII).startsWith("S\n");
        }

        /** 시작 표시 "S" 다음 줄의 내용. */
        synchronized String[] report() {
            String text = report.toString(US_ASCII);
            if (text.startsWith("S\n")) {
                text = text.substring(2);
            }
            return text.isBlank() ? new String[0] : text.strip().split(" ");
        }
    }
}
