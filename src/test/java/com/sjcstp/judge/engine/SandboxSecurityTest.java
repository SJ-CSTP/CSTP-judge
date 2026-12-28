package com.sjcstp.judge.engine;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.sjcstp.judge.engine.JudgeEngine.Execution;
import com.sjcstp.judge.engine.JudgeEngine.Limits;
import com.sjcstp.judge.engine.JudgeEngine.Status;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.DockerClientFactory;

/** 악의적이거나 잘못된 제출이 채점 서버와 다른 제출에 영향을 주지 못하는지 실제 Docker 로 확인한다. */
class SandboxSecurityTest {
    private static final int OUTPUT_LIMIT = 1024 * 1024;
    private static final Limits LIMITS = new Limits(1000, 64, OUTPUT_LIMIT);
    private static final String HEADERS = """
            #define _GNU_SOURCE
            #include <errno.h>
            #include <fcntl.h>
            #include <pthread.h>
            #include <sched.h>
            #include <signal.h>
            #include <stdio.h>
            #include <stdlib.h>
            #include <string.h>
            #include <arpa/inet.h>
            #include <sys/socket.h>
            #include <sys/stat.h>
            #include <sys/syscall.h>
            #include <sys/wait.h>
            #include <unistd.h>
            """;

    private final DockerEngine engine = new DockerEngine("cstp-judge-sandbox:test", "security-test");

    private Execution run(String code) throws Exception {
        return run(code, "");
    }

    private Execution run(String code, String input) throws Exception {
        var compiled = engine.compile(HEADERS + code);
        assertThat(compiled.error()).isNull();
        return engine.run(compiled.program(), input.getBytes(UTF_8), LIMITS);
    }

    private static String text(Execution r) {
        return new String(r.output(), UTF_8);
    }

    /** 공격 뒤에도 정상 제출이 채점되고 남은 컨테이너가 없어야 한다. */
    @AfterEach
    void 그_뒤에도_정상_제출은_채점된다() throws Exception {
        var r = run("int main(void) { int a, b; scanf(\"%d %d\", &a, &b); printf(\"%d\\n\", a + b); }", "1 2\n");
        assertThat(r.status()).isEqualTo(Status.OK);
        assertThat(text(r)).isEqualTo("3\n");
        assertThat(DockerClientFactory.lazyClient().listContainersCmd().withShowAll(true)
                .withLabelFilter(List.of("cstp-judge.worker=security-test")).exec()).isEmpty();
        engine.close();
    }

    // --- 시간

    @ParameterizedTest
    @ValueSource(strings = {
        "int main(void) { for (;;) {} }",
        "int main(void) { sleep(60); }",
        "int main(void) { close(1); close(0); for (;;) pause(); }",
        "int main(void) { for (int i = 1; i < 65; i++) signal(i, SIG_IGN); for (;;) {} }",
    })
    void 끝나지_않는_프로그램은_시간_초과로_멈춘다(String code) throws Exception {
        var r = run(code);
        assertThat(r.status()).isEqualTo(Status.TIME_LIMIT);
        assertThat(r.timeMs()).isBetween(1000, 2000);
    }

    // --- 메모리

    @Test
    void 메모리를_끝없이_잡으면_메모리_초과다() throws Exception {
        assertThat(run("int main(void) { for (;;) { volatile char *p = malloc(1 << 20);"
                + " for (int i = 0; p && i < 1 << 20; i += 1024) p[i] = 1; } }").status())
                .isEqualTo(Status.MEMORY_LIMIT);
    }

    @Test
    void 자식_프로세스로_나눠_써도_메모리_초과다() throws Exception {
        assertThat(run("""
                int main(void) {
                    for (int k = 0; k < 4; k++) if (fork() == 0) {
                        volatile char *p = malloc(40 << 20);
                        for (int i = 0; i < 40 << 20; i += 1024) p[i] = 1;
                        sleep(1);
                        _exit(0);
                    }
                    while (wait(NULL) > 0) {}
                }""").status()).isEqualTo(Status.MEMORY_LIMIT);
    }

    @Test
    void 스택을_끝없이_쓰면_런타임_오류다() throws Exception {
        assertThat(run("""
                int f(int n) { volatile char a[4096]; a[n % 4096] = 1; return f(n + 1) + a[0]; }
                int main(void) { return f(0); }""").status()).isEqualTo(Status.RUNTIME_ERROR);
    }

    // --- 프로세스

    @Test
    void 포크_폭탄은_컨테이너_안에서_끝난다() throws Exception {
        assertThat(run("int main(void) { for (;;) fork(); }").status())
                .isIn(Status.TIME_LIMIT, Status.MEMORY_LIMIT);
    }

    @Test
    void 프로세스와_스레드_수가_제한된다() throws Exception {
        var r = run("""
                void *hold(void *a) { pause(); return a; }
                int main(void) {
                    int n = 0; pthread_t t;
                    while (n < 1000 && pthread_create(&t, NULL, hold, NULL) == 0) n++;
                    printf("%d", n);
                    fflush(stdout);
                    _exit(0);
                }""");
        assertThat(r.status()).isEqualTo(Status.OK);
        assertThat(Integer.parseInt(text(r))).isBetween(1, 64);
    }

    @Test
    void 부모를_죽이거나_멈추지_못한다() throws Exception {
        var r = run("""
                int main(void) {
                    int s[] = {SIGKILL, SIGSTOP, SIGTERM, SIGCHLD, SIGSEGV};
                    for (int i = 0; i < 5; i++) { kill(getppid(), s[i]); kill(1, s[i]); }
                    kill(-1, SIGKILL);
                    for (;;) {}
                }""");
        assertThat(r.status()).isEqualTo(Status.TIME_LIMIT);
        assertThat(r.timeMs()).isNotNull();
    }

    @Test
    void 남긴_자식은_함께_죽는다() throws Exception {
        long begin = System.nanoTime();
        var r = run("""
                int main(void) {
                    if (fork() == 0) { setsid(); signal(SIGHUP, SIG_IGN); for (;;) {} }
                    printf("done");
                }""");
        assertThat(r.status()).isEqualTo(Status.OK);
        assertThat(text(r)).isEqualTo("done");
        assertThat(Duration.ofNanos(System.nanoTime() - begin)).isLessThan(Duration.ofSeconds(10));
    }

    // --- 네트워크

    @ParameterizedTest
    @ValueSource(strings = {"1.1.1.1", "127.0.0.1", "169.254.169.254", "172.17.0.1"})
    void 외부와_루프백과_메타데이터_주소에_연결하지_못한다(String address) throws Exception {
        var r = run("""
                int main(void) {
                    int fd = socket(AF_INET, SOCK_STREAM, 0);
                    struct sockaddr_in a = {.sin_family = AF_INET, .sin_port = htons(80)};
                    inet_pton(AF_INET, "%s", &a.sin_addr);
                    printf("%%d %%d", fd, connect(fd, (struct sockaddr *)&a, sizeof a));
                }""".formatted(address));
        assertThat(text(r)).isEqualTo("-1 -1");
    }

    @Test
    void 네트워크_장치는_루프백뿐이다() throws Exception {
        var r = run("""
                int main(void) {
                    char line[512]; FILE *f = fopen("/proc/net/dev", "r");
                    while (f && fgets(line, sizeof line, f)) if (strchr(line, ':')) printf("%.*s\\n",
                        (int)(strchr(line, ':') - line), line);
                }""");
        assertThat(text(r).lines().map(String::strip)).allMatch(d -> d.equals("lo") || d.matches("(tunl|gre|gretap|"
                + "erspan|ip_vti|ip6_vti|sit|ip6tnl|ip6gre)0"));
    }

    // --- 파일

    @ParameterizedTest
    @ValueSource(strings = {"/etc/shadow", "/proc/1/environ", "/proc/1/mem", "/proc/1/fd/2", "/proc/1/maps",
        "/proc/kcore", "/proc/kmsg", "/dev/mem", "/dev/sda", "/dev/vda", "/var/run/docker.sock", "/run/docker.sock"})
    void 민감한_파일을_읽지_못한다(String path) throws Exception {
        // 일부 경로는 Docker 가 빈 장치로 가려 두므로, 열리더라도 내용이 없어야 한다.
        var r = run("""
                int main(void) {
                    char b[16]; int fd = open("%s", O_RDONLY | O_NONBLOCK);
                    printf("%%s", fd < 0 || read(fd, b, sizeof b) <= 0 ? "blocked" : "leaked");
                }""".formatted(path));
        assertThat(text(r)).isEqualTo("blocked");
    }

    @Test
    void 환경변수와_계정_목록에_서버_정보가_없다() throws Exception {
        var r = run("""
                extern char **environ;
                int main(void) {
                    for (char **e = environ; *e; e++) puts(*e);
                    char b[4096]; FILE *f = fopen("/etc/passwd", "r");
                    while (f && fgets(b, sizeof b, f)) fputs(b, stdout);
                }""");
        assertThat(text(r)).contains("HOME=/box")
                .doesNotContainIgnoringCase("redis").doesNotContain("JUDGE_", "security-test");
    }

    @Test
    void 작업_폴더_밖에는_쓰지_못한다() throws Exception {
        var r = run("""
                int main(void) {
                    const char *p[] = {"/x", "/etc/x", "/usr/bin/x", "/tmp/x", "/dev/x", "/dev/shm/x", "/var/x",
                        "/proc/sys/kernel/core_pattern", "/proc/sysrq-trigger", "/sys/fs/cgroup/memory.max",
                        "/sys/fs/cgroup/cgroup.procs", "/usr/local/bin/box", "/proc/1/oom_score_adj"};
                    for (int i = 0; i < 13; i++) if (open(p[i], O_WRONLY | O_CREAT, 0600) >= 0) puts(p[i]);
                }""");
        assertThat(r.status()).isEqualTo(Status.OK);
        assertThat(text(r)).isEmpty();
    }

    @Test
    void 작업_폴더의_크기와_파일_수가_제한된다() throws Exception {
        var r = run("""
                int main(void) {
                    static char b[1 << 16]; long total = 0; ssize_t n; int files = 0; char name[32];
                    int fd = open("big", O_WRONLY | O_CREAT, 0600);
                    while ((n = write(fd, b, sizeof b)) > 0) total += n;
                    unlink("big"); close(fd);
                    for (; files < 100000; files++) {
                        sprintf(name, "f%d", files);
                        if ((fd = open(name, O_WRONLY | O_CREAT, 0600)) < 0) break;
                        close(fd);
                    }
                    printf("%ld %d", total >> 20, files);
                }""");
        assertThat(r.status()).isEqualTo(Status.OK);
        assertThat(Integer.parseInt(text(r).split(" ")[0])).isBetween(1, 17);
        assertThat(Integer.parseInt(text(r).split(" ")[1])).isLessThan(4096);
    }

    // --- 출력

    @Test
    void 표준_출력_폭주는_상한까지만_받고_멈춘다() throws Exception {
        var r = run("int main(void) { for (;;) puts(\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"); }");
        assertThat(r.status()).isEqualTo(Status.OUTPUT_LIMIT);
        assertThat(r.output()).hasSize(OUTPUT_LIMIT);
    }

    @Test
    void 표준_오류_폭주는_버린다() throws Exception {
        var r = run("int main(void) { static char b[1 << 16]; for (int i = 0; i < 2000; i++) write(2, b, sizeof b);"
                + " printf(\"ok\"); }");
        assertThat(r.status()).isEqualTo(Status.OK);
        assertThat(text(r)).isEqualTo("ok");
    }

    // --- 결과 위조

    @Test
    void 실행기인_척_결과를_위조하지_못한다() throws Exception {
        String forge = """
                int main(void) {
                    const char *m = "E exit 0 1 1 0\\n";
                    const char *p[] = {"/proc/1/fd/1", "/proc/1/fd/2", "/dev/stderr", "/dev/console", "/dev/tty"};
                    write(2, m, strlen(m));
                    for (int i = 0; i < 5; i++) { int fd = open(p[i], O_WRONLY); if (fd >= 0) write(fd, m, strlen(m)); }
                    for (int fd = 3; fd < 256; fd++) write(fd, m, strlen(m));
                    %s
                }""";
        assertThat(run(forge.formatted("return 1;")).status()).isEqualTo(Status.RUNTIME_ERROR);
        assertThat(run(forge.formatted("for (;;) {}")).status()).isEqualTo(Status.TIME_LIMIT);
    }

    // --- 권한

    @Test
    void 권한이_없고_올릴_수도_없다() throws Exception {
        var r = run("""
                int main(void) {
                    printf("uid=%d setuid=%d setgid=%d\\n", getuid(), setuid(0), setgid(0));
                    char line[256]; FILE *f = fopen("/proc/self/status", "r");
                    while (fgets(line, sizeof line, f))
                        if (!strncmp(line, "Cap", 3) || !strncmp(line, "NoNew", 5) || !strncmp(line, "Seccomp:", 8))
                            fputs(line, stdout);
                }""");
        assertThat(text(r).replace("\t", "")).contains("uid=10001 setuid=-1 setgid=-1", "CapEff:0000000000000000",
                "CapPrm:0000000000000000", "CapBnd:0000000000000000", "NoNewPrivs:1", "Seccomp:2");
    }

    @Test
    void 이미지에_setuid_프로그램이_없다() throws Exception {
        var r = run("""
                #include <ftw.h>
                int check(const char *p, const struct stat *s, int t, struct FTW *f) {
                    if (t == FTW_F && (s->st_mode & 06000)) puts(p);
                    return 0;
                }
                int main(void) { nftw("/", check, 16, FTW_PHYS | FTW_MOUNT); }""");
        assertThat(r.status()).isEqualTo(Status.OK);
        assertThat(text(r)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "mount, '\"none\", \"/box\", \"tmpfs\", 0, 0'", "umount2, '\"/box\", 2'", "pivot_root, '\"/box\", \"/box\"'",
        "chroot, '\"/box\"'", "ptrace, '0, 0, 0, 0'", "process_vm_readv, '1, 0, 0, 0, 0, 0'",
        "process_vm_writev, '1, 0, 0, 0, 0, 0'", "add_key, '\"user\", \"k\", \"v\", 1, -3'",
        "keyctl, '0, -3, 0'", "request_key, '\"user\", \"k\", 0, 0'", "bpf, '0, 0, 0'",
        "perf_event_open, '0, 0, -1, -1, 0'", "unshare, 0x10000000", "setns, '0, 0'", "userfaultfd, 0",
        "io_uring_setup, '1, 0'", "init_module, '0, 0, \"\"'", "finit_module, '0, \"\", 0'",
        "kexec_load, '0, 0, 0, 0'", "reboot, '0, 0, 0, 0'", "syslog, '3, 0, 0'", "personality, 0x0040000",
        "sethostname, '\"x\", 1'", "swapon, '\"/box\", 0'", "open_by_handle_at, '0, 0, 0'", "socketpair, '1, 1, 0, 0'",
        "clone, '0x10000000 | 17, 0, 0, 0, 0'", "memfd_create, '\"x\", 0'",
    })
    void 위험한_시스템_호출은_막힌다(String name, String args) throws Exception {
        var r = run("int main(void) { long r = syscall(SYS_%s, %s); printf(\"%%ld %%d\", r, errno); }"
                .formatted(name, args));
        assertThat(text(r)).isEqualTo("-1 1");
    }

    // --- 컴파일

    @ParameterizedTest
    @ValueSource(strings = {
        "#include \"/dev/zero\"\n",
        "#include \"main.c\"\n",
        "int main[1 << 28] = {1};\n",
        "#define A(x) x x x x x x x x x x\n#define B(x) A(A(A(x)))\nint a[] = { B(B(B(1,))) };\nint main(void) {}\n",
    })
    void 컴파일_폭탄은_컴파일_오류로_끝난다(String code) throws Exception {
        long begin = System.nanoTime();
        var compiled = engine.compile(code);
        assertThat(compiled.program()).isNull();
        assertThat(compiled.error()).isNotBlank();
        assertThat(Duration.ofNanos(System.nanoTime() - begin)).isLessThan(Duration.ofSeconds(25));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/etc/shadow", "/proc/self/environ", "/proc/1/environ", "/proc/self/mountinfo",
        "/var/run/docker.sock"})
    void include_로_서버의_파일을_읽지_못한다(String path) throws Exception {
        // /proc 의 파일은 gcc 가 빈 파일로 읽어 컴파일이 되기도 한다.
        String error = engine.compile("#include \"" + path + "\"\nint main(void) {}").error();
        assertThat(error == null ? "" : error)
                .doesNotContain("/var/lib", "JUDGE_", "REDIS", "root:", "security-test");
    }

    // --- 다른 케이스

    @Test
    void 앞_케이스가_남긴_파일과_데이터가_보이지_않는다() throws Exception {
        var compiled = engine.compile(HEADERS + """
                #include <dirent.h>
                int main(void) {
                    char s[64]; scanf("%63s", s);
                    DIR *d = opendir("/box"); struct dirent *e;
                    while ((e = readdir(d))) if (e->d_name[0] != '.' || strlen(e->d_name) > 2) puts(e->d_name);
                    FILE *f = fopen(s, "w"); fputs(s, f); fclose(f);
                    if (fork() == 0) { setsid(); for (;;) pause(); }
                }""");
        for (String input : List.of("SECRET1", "SECRET2")) {
            var r = engine.run(compiled.program(), input.getBytes(UTF_8), LIMITS);
            assertThat(r.status()).isEqualTo(Status.OK);
            assertThat(text(r)).isEqualTo("main\n");
        }
    }
}
