package com.sjcstp.judge.worker;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.Arrays;

final class Text {

    /** UTF-8 로 maxBytes 를 넘지 않게 앞부분만 남긴다. 글자 중간에서 자르지 않는다. */
    static String head(String text, int maxBytes) {
        byte[] bytes = text.getBytes(UTF_8);
        if (bytes.length <= maxBytes) {
            return new String(bytes, UTF_8);
        }
        int end = maxBytes;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, UTF_8);
    }

    /** 각 줄 끝의 공백과 마지막 줄바꿈들을 무시하고 비교한다. */
    static boolean sameOutput(String actual, String expected) {
        return normalize(actual).equals(normalize(expected));
    }

    private static String normalize(String output) {
        return String.join("\n", Arrays.stream(output.split("\n", -1)).map(String::stripTrailing).toList())
                .stripTrailing();
    }

    private Text() {}
}
