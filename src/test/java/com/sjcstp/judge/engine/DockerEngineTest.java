package com.sjcstp.judge.engine;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.dockerjava.api.model.Container;
import com.sjcstp.judge.engine.JudgeEngine.Limits;
import com.sjcstp.judge.engine.JudgeEngine.Status;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.images.builder.ImageFromDockerfile;

class DockerEngineTest {
    private static final Limits LIMITS = new Limits(1000, 64, 1024 * 1024);

    private final DockerEngine engine = new DockerEngine("cstp-judge-sandbox:test", "engine-test");

    private JudgeEngine.Execution run(String code, String input, Limits limits) throws Exception {
        var compiled = engine.compile(code);
        assertThat(compiled.error()).isNull();
        return engine.run(compiled.program(), input.getBytes(UTF_8), limits);
    }

    @Test
    void 입력을_읽어_출력하고_시간과_메모리를_잰다() throws Exception {
        var r = run("""
                #include <stdio.h>
                #include <math.h>
                int main(void) { double a; scanf("%lf", &a); printf("한글 %.1f\\n", sqrt(a)); return 0; }
                """, "16\n", LIMITS);
        assertThat(r.status()).isEqualTo(Status.OK);
        assertThat(new String(r.output(), UTF_8)).isEqualTo("한글 4.0\n");
        assertThat(r.timeMs()).isBetween(0, 200);
        assertThat(r.memoryKb() == null || r.memoryKb() < 10_000).isTrue();
    }

    @Test
    void 컨테이너_기동_시간은_실행_시간에_넣지_않는다() throws Exception {
        var r = run("#include <unistd.h>\nint main(void) { usleep(100000); return 0; }", "",
                new Limits(150, 16, 1024));
        assertThat(r.status()).isEqualTo(Status.OK);
        assertThat(r.timeMs()).isBetween(100, 150);
    }

    @Test
    void 가장_작은_메모리_제한에서도_실행된다() throws Exception {
        assertThat(run("int main(void) { return 0; }", "x".repeat(3_000_000), new Limits(1000, 16, 1024)).status())
                .isEqualTo(Status.OK);
    }

    @Test
    void 제한을_조금_넘긴_메모리도_잡는다() throws Exception {
        var r = run("""
                #include <stdlib.h>
                int main(void) {
                    volatile char *p = malloc(70 << 20);
                    for (int i = 0; i < 70 << 20; i += 1024) p[i] = 1;
                    return 0;
                }
                """, "", LIMITS);
        assertThat(r.status()).isEqualTo(Status.MEMORY_LIMIT);
        assertThat(r.memoryKb()).isGreaterThan(64 * 1024);
    }

    @Test
    void 비정상_종료는_런타임_오류다() throws Exception {
        assertThat(run("int main(void) { return 3; }", "", LIMITS).status()).isEqualTo(Status.RUNTIME_ERROR);
        assertThat(run("int main(void) { *(volatile int *)0 = 1; }", "", LIMITS).status())
                .isEqualTo(Status.RUNTIME_ERROR);
        assertThat(run("#include <stdlib.h>\nint main(void) { abort(); }", "", LIMITS).status())
                .isEqualTo(Status.RUNTIME_ERROR);
    }

    @Test
    void 컴파일_오류에_서버_경로가_없다() throws Exception {
        var error = engine.compile("#include <stdio.h>\nint main(void) { foo(); return 0 }").error();
        assertThat(error).contains("main.c:2").contains("error:").doesNotContain("/box", "/usr");
        assertThat(engine.compile("int foo(void); int main(void) { return foo(); }").error())
                .contains("foo").doesNotContain("/box", "/usr");
    }

    @Test
    void 이미지나_컴파일러_문제는_환경_오류다() {
        try (var missing = new DockerEngine("cstp-judge-sandbox:none", "engine-test");
                var broken = new DockerEngine(imageWithBrokenCompiler(), "engine-test")) {
            assertThatThrownBy(() -> missing.compile("int main(void){}")).isInstanceOf(EngineException.class);
            assertThatThrownBy(() -> broken.compile("int main(void){}")).isInstanceOf(EngineException.class)
                    .hasMessageContaining("컴파일러가 동작하지 않습니다");
            assertThatThrownBy(() -> engine.run("not elf".getBytes(UTF_8), new byte[0], LIMITS))
                    .isInstanceOf(EngineException.class);
        }
    }

    /** gcc 는 있지만 본체인 cc1 이 없어, 오류만 보면 튜티의 컴파일 오류처럼 보이는 이미지. */
    private static String imageWithBrokenCompiler() {
        return new ImageFromDockerfile("cstp-judge-sandbox-broken:test", false)
                .withDockerfileFromBuilder(b -> b.from("cstp-judge-sandbox:test")
                        .user("0").run("find /usr/libexec -name cc1 -delete").user("10001:10001").build())
                .get();
    }

    @Test
    void 시작할_때_자기가_남긴_컨테이너만_지운다() {
        var docker = DockerClientFactory.lazyClient();
        String mine = leftover("engine-test");
        String others = leftover("other-worker");
        try {
            engine.prepare();
            var ids = docker.listContainersCmd().withShowAll(true).withLabelFilter(List.of("cstp-judge")).exec()
                    .stream().map(Container::getId).toList();
            assertThat(ids).contains(others).doesNotContain(mine);
        } finally {
            docker.removeContainerCmd(others).withForce(true).exec();
        }
    }

    private static String leftover(String workerId) {
        return DockerClientFactory.lazyClient().createContainerCmd("cstp-judge-sandbox:test")
                .withLabels(Map.of(DockerEngine.LABEL, "sandbox", DockerEngine.WORKER_LABEL, workerId))
                .exec().getId();
    }
}
