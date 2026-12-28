/*
 * 샌드박스 컨테이너의 PID 1. 워커가 stdin 으로 보낸 파일과 입력을 받아 명령 하나를 실행하고 결과를 알린다.
 *
 *   box <제한시간ms> <파일크기> <입력크기> <파일이름> <명령> [인자...]
 *
 * 결과는 컨테이너의 stderr 로만 보낸다. 튜티 프로그램의 stderr 는 /dev/null 이고, 이 프로세스는
 * dumpable 이 아니라 /proc/1/fd, /proc/1/mem, ptrace 로도 열 수 없으므로 결과를 위조할 수 없다.
 *   "S"                                   실행 직전
 *   "E <exit|signal> <값> <us> <KB> <OOM 횟수>"  종료
 *   "T <us> <KB> <OOM 횟수>"               시간 초과
 *   "X <단계> <errno>"                    채점 환경 문제
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static void fail(const char *step) {
    dprintf(2, "X %s %d\n", step, errno);
    _exit(1);
}

static long long now_us(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000LL + t.tv_nsec / 1000;
}

static void receive(const char *path, long size, mode_t mode) {
    char buf[65536];
    int fd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, mode);
    if (fd < 0) fail("create");
    while (size > 0) {
        ssize_t n = read(0, buf, size < (long)sizeof buf ? size : (long)sizeof buf);
        if (n <= 0) fail("receive");
        if (write(fd, buf, n) != n) fail("write");
        size -= n;
    }
    close(fd);
}

/* cgroup v2 에서만 읽힌다. 없으면 0 이고 워커가 Docker 의 OOMKilled 로 판단한다. */
static long oom_kills(void) {
    char line[128];
    long count = 0;
    FILE *f = fopen("/sys/fs/cgroup/memory.events", "r");
    if (!f) return 0;
    while (fgets(line, sizeof line, f)) sscanf(line, "oom_kill %ld", &count);
    fclose(f);
    return count;
}

int main(int argc, char **argv) {
    if (argc < 6) fail("usage");
    long long limit_us = atoll(argv[1]) * 1000;
    receive(argv[4], atol(argv[2]), 0700);
    receive(".input", atol(argv[3]), 0600);
    int input = open(".input", O_RDONLY | O_CLOEXEC);
    int null = open("/dev/null", O_WRONLY | O_CLOEXEC);
    if (input < 0 || null < 0 || unlink(".input") != 0) fail("open");

    int go[2], exec_error[2];
    if (pipe2(go, O_CLOEXEC) != 0 || pipe2(exec_error, O_CLOEXEC) != 0) fail("pipe");

    sigset_t chld, old;
    sigemptyset(&chld);
    sigaddset(&chld, SIGCHLD);
    sigprocmask(SIG_BLOCK, &chld, &old);

    pid_t child = fork();
    if (child < 0) fail("fork");
    if (child == 0) {
        char c;
        /* 메모리가 모자라면 이 프로세스가 아니라 튜티 프로그램이 먼저 죽게 한다. */
        int adj = open("/proc/self/oom_score_adj", O_WRONLY | O_CLOEXEC);
        if (adj >= 0) {
            (void)!write(adj, "1000", 4);
            close(adj);
        }
        close(go[1]);
        if (read(go[0], &c, 1) != 1) _exit(1);
        dup2(input, 0);
        dup2(null, 2);
        sigprocmask(SIG_SETMASK, &old, NULL);
        execvp(argv[5], argv + 5);
        c = (char)errno;
        (void)!write(exec_error[1], &c, 1);
        _exit(1);
    }
    close(exec_error[1]);
    close(0);
    close(1);
    if (prctl(PR_SET_DUMPABLE, 0) != 0) fail("dumpable");
    dprintf(2, "S\n");
    long long start = now_us();
    if (write(go[1], "g", 1) != 1) fail("start");

    int status = 0, timed_out = 0;
    struct rusage usage;
    memset(&usage, 0, sizeof usage);
    while (wait4(child, &status, WNOHANG, &usage) != child) {
        long long left = start + limit_us - now_us();
        if (left <= 0) {
            timed_out = 1;
            kill(-1, SIGKILL);
            wait4(child, &status, 0, &usage);
            break;
        }
        struct timespec t = {left / 1000000, (left % 1000000) * 1000};
        sigtimedwait(&chld, NULL, &t);
        /* 튜티가 남긴 다른 자식도 여기로 온다. 위의 wait4 가 본 프로세스만 기다린다. */
    }
    long long elapsed = now_us() - start;

    char err;
    if (read(exec_error[0], &err, 1) == 1) {
        errno = err;
        fail("exec");
    }
    if (timed_out)
        dprintf(2, "T %lld %ld %ld\n", elapsed, usage.ru_maxrss, oom_kills());
    else
        dprintf(2, "E %s %d %lld %ld %ld\n", WIFEXITED(status) ? "exit" : "signal",
                WIFEXITED(status) ? WEXITSTATUS(status) : WTERMSIG(status), elapsed, usage.ru_maxrss, oom_kills());
    /* PID 1 이 끝나면 남은 자식도 커널이 모두 죽인다. */
    return 0;
}
