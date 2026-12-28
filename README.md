# CSTP-judge

제출된 C 코드를 격리된 컨테이너에서 컴파일, 실행하는 채점 워커. API 서버와 Redis 로만 통신하고 별도 서버에 배포한다. 설계 문서와 큐 계약은 CSTP-docs(비공개)가 원본이다.

```
judge:jobs → 워커 → STARTED → 컴파일 컨테이너 → 케이스마다 새 컨테이너 → FINISHED → judge:events
```

## 실행

Java 21 과 Docker 가 필요하다.

```bash
./gradlew build                     # 샌드박스 이미지를 만들고 보안 테스트까지 실제 Docker 로 실행
docker build -t cstp-judge-sandbox:test sandbox
JUDGE_SANDBOX_IMAGE=cstp-judge-sandbox:test ./gradlew bootRun
```

| 환경변수 | 기본값 | |
|---|---|---|
| `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD` | localhost, 6379, 없음 | |
| `JUDGE_CONCURRENCY` | 2 | 동시에 채점하는 제출 수 |
| `JUDGE_WORKER_ID` | 호스트 이름 | 처리 중 목록과 남은 컨테이너의 주인을 가리는 값. **컨테이너로 띄우면 꼭 지정한다.** 새로 만들 때마다 호스트 이름이 바뀌어 처리 중이던 작업을 못 찾는다. 워커마다 달라야 한다 |
| `JUDGE_SANDBOX_IMAGE` | 워커와 같은 커밋의 샌드박스 | 없으면 시작할 때 받는다 |

배포
- 워커에 `/var/run/docker.sock` 을 연결한다. 호스트의 Docker 를 제어하는 권한이므로 다른 서비스와 같은 서버에 두지 않는다.
- 샌드박스 이미지도 미리 받아 둔다(`docker pull ghcr.io/sj-cstp/tutoring-judge-sandbox:<태그>`). 방화벽을 닫은 뒤에는 받을 수 없다.
- 종료 신호를 받으면 6초까지 기다렸다가 끝나지 않은 작업을 큐로 되돌린다. 보통 7초, 길어도 9초쯤 걸리고 Redis 가 응답하지 않으면 더 걸리므로 강제 종료까지 15초를 준다(`stop_grace_period`). 그 전에 죽어도 다음 시작 때 복구한다.

이미지: `main` 은 `dev` 와 커밋 SHA, `v1.2.3` 태그는 `v1.2.3` 과 `prod`.

## 격리

컨테이너는 네트워크 없음, 읽기 전용 루트, 작업 폴더만 크기 제한 tmpfs, 메모리(스왑 없음), CPU 1개, 프로세스 64개, 일반 사용자, 권한 전부 제거, `no-new-privileges`, 허용 목록 seccomp([seccomp.json](src/main/resources/seccomp.json))로 띄운다.

- 코드와 그 케이스의 입력은 stdin 으로 넣는다. 예상 출력과 다른 케이스의 입력은 넣지 않고, 비교는 워커가 한다.
- 컨테이너의 첫 프로세스는 [box.c](sandbox/box.c)다. 튜티 프로그램을 자식으로 실행해 시간, 메모리, 종료 상태를 재고, 튜티가 열 수 없는 컨테이너 stderr 로 알린다. 튜티의 stderr 는 버린다.
- 시간은 프로그램을 시작한 때부터 잰다. 컨테이너 기동과 입력 전송은 들어가지 않는다.
- `memoryKb` 는 커널이 센 최대 사용량이고 1MB 안팎의 오차가 있다. 0 으로 나오거나 재지 못하면 null 이다.
- 컴파일은 gcc 14(musl), `-std=gnu17 -O2 -static -lm`, 10초, 512MB. 컴파일러가 망가졌는지는 정상 코드를 컴파일해 확인하고, 망가졌으면 `SYSTEM_ERROR` 로 보낸다.

| 결과 | 조건(위에서부터 판단) |
|---|---|
| `SYSTEM_ERROR` | Docker, 이미지, 실행기 문제나 계약을 벗어난 작업 |
| `OUTPUT_LIMIT_EXCEEDED` | 출력이 1MB(예상 출력의 두 배가 더 크면 그만큼)를 넘음 |
| `MEMORY_LIMIT_EXCEEDED` | OOM 이 있었거나 최대 사용량이 제한을 넘음 |
| `TIME_LIMIT_EXCEEDED` | 벽시계 시간이 제한을 넘음 |
| `RUNTIME_ERROR` | 시그널로 죽거나 0 이 아닌 값으로 끝남. 스택 초과(8MB)도 여기 |
| `WRONG_ANSWER`, `ACCEPTED` | 출력 비교 |

보안 테스트는 [SandboxSecurityTest](src/test/java/com/sjcstp/judge/engine/SandboxSecurityTest.java)에 있다.

## 채점 시간

10케이스 제출([03-grade](samples/c/03-grade.json)) 10건, 전부 `ACCEPTED`. 기준은 평균 30초 이내.

| 동시 처리 | 10건 전체 | 1건당 처리량 | 제출 하나의 평균 채점 시간 |
|---|---|---|---|
| 1 | 13.8초 | 1.38초 | 1.38초 |
| 2 | 9.0초 | 0.90초 | 1.81초 |
| 4 | 7.7초 | 0.77초 | 3.09초 |

2026-12-29, MacBook Air(Apple M5), Docker Desktop 29.5(CPU 10개, 메모리 8GB), 다른 컨테이너 12개가 떠 있는 상태. 실제 서버에서는 `python3 scripts/measure.py` 로 다시 잰다. GitHub Actions(ubuntu-latest, x86_64)에서는 동시 1 이 1.16초, 동시 2 가 1.44초였고, 실행할 때마다 요약에 남는다.

다른 엔진과의 비교는 [docs/engine-comparison.md](docs/engine-comparison.md).

## 예제 문제

`samples/c/NN-이름.json` 12개. 정답 코드(`solution`)가 실제 채점에서 통과하는지 테스트한다.
