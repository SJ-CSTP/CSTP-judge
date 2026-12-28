# CSTP-judge

제출된 C 코드를 격리된 컨테이너에서 컴파일, 실행하는 채점 워커. API 서버와 Redis 로만 통신하고 별도 서버에 배포한다. 설계 문서는 CSTP-docs(비공개)가 원본이다.

Java 21 과 Docker 가 필요하다. `./gradlew build`
