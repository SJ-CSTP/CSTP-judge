FROM --platform=$BUILDPLATFORM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /src
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
RUN ./gradlew --no-daemon dependencies --configuration runtimeClasspath >/dev/null
COPY src/main src/main
RUN ./gradlew --no-daemon bootJar

FROM eclipse-temurin:21-jre-alpine
LABEL cstp-judge=worker-image
# 워커와 같은 커밋에서 만든 샌드박스를 쓰게 태그를 이미지에 새긴다.
ARG SANDBOX_IMAGE=ghcr.io/sj-cstp/tutoring-judge-sandbox:dev
ENV JUDGE_SANDBOX_IMAGE=$SANDBOX_IMAGE
COPY --from=build /src/build/libs/cstp-judge-*.jar /app/app.jar
# docker.sock 을 열어야 해서 root 로 실행한다. 제출 코드는 이 컨테이너가 아니라 샌드박스에서만 돈다.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-jar", "/app/app.jar"]
