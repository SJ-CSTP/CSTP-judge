package com.sjcstp.judge.engine;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CompileMessageTest {
    @Test
    void 절대_경로의_폴더를_지운다() {
        assertThat(CompileMessage.withoutPaths("/box/main.c:3:1: error: x")).isEqualTo("main.c:3:1: error: x");
        assertThat(CompileMessage.withoutPaths(
                "/usr/lib/gcc/x86_64-alpine-linux-musl/14.2.0/../../../../bin/ld: /box/ccA.o: in function `main':"))
                .isEqualTo("ld: ccA.o: in function `main':");
        assertThat(CompileMessage.withoutPaths("from </usr/include/stdio.h>")).isEqualTo("from <stdio.h>");
    }

    @Test
    void 코드의_나눗셈과_주석은_그대로_둔다() {
        String line = "    3 | int x = a/b/c; // 나눗셈 a / b";
        assertThat(CompileMessage.withoutPaths(line)).isEqualTo(line);
    }
}
