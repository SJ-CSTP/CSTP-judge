package com.sjcstp.judge.worker;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TextTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'3\\n'      | '3'         | true",
        "'3 \\t\\n\\n' | '3\\n'      | true",
        "'1\\r\\n2'   | '1\\n2\\n'   | true",
        "'a  \\n b'  | 'a\\n b'     | true",
        "'\\n3'      | '3'         | false",
        "' 3'       | '3'         | false",
        "'1\\n\\n2'   | '1\\n2'      | false",
        "'1  2'     | '1 2'       | false",
        "''         | '\\n'        | true",
        "'a'        | 'A'         | false",
    })
    void 줄_끝_공백과_마지막_줄바꿈만_무시한다(String actual, String expected, boolean same) {
        assertThat(Text.sameOutput(unescape(actual), unescape(expected))).isEqualTo(same);
    }

    private static String unescape(String s) {
        return s.replace("\\n", "\n").replace("\\t", "\t").replace("\\r", "\r");
    }

    @Test
    void 글자_중간에서_자르지_않는다() {
        assertThat(Text.head("가나다", 8)).isEqualTo("가나");
        assertThat(Text.head("a😀", 4)).isEqualTo("a");
        assertThat(Text.head("가나다", 9)).isEqualTo("가나다");
        assertThat(Text.head("\uFFFD".repeat(5000), 4096).getBytes(UTF_8)).hasSizeLessThanOrEqualTo(4096);
    }
}
