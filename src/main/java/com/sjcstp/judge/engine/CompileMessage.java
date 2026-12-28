package com.sjcstp.judge.engine;

import java.util.regex.Pattern;

final class CompileMessage {
    /** 절대 경로의 폴더 부분. 파일 이름은 남겨 어떤 파일의 오류인지 알 수 있게 한다. */
    private static final Pattern DIRECTORIES = Pattern.compile("(?<![\\w./])/+(?:[\\w.+-]+/+)+");

    static String withoutPaths(String message) {
        return DIRECTORIES.matcher(message).replaceAll("");
    }

    private CompileMessage() {}
}
