# 제출 코드를 컴파일하고 실행하는 이미지. 비밀값과 문제 데이터를 넣지 않는다.
FROM alpine:3.22
RUN apk add --no-cache gcc musl-dev
COPY box.c /tmp/box.c
RUN gcc -std=gnu17 -O2 -Wall -Wextra -Werror -static -o /usr/local/bin/box /tmp/box.c \
    && rm /tmp/box.c \
    && find / -xdev -perm /6000 -type f -exec chmod a-s {} + \
    && mkdir /box
LABEL cstp-judge=sandbox-image
WORKDIR /box
USER 10001:10001
ENTRYPOINT ["/usr/local/bin/box"]
