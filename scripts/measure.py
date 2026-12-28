#!/usr/bin/env python3
"""워커 이미지로 10케이스 제출의 채점 시간을 잰다. 먼저 이미지를 만든다.

  docker build -t cstp-judge-sandbox:test sandbox
  docker build -t cstp-judge-worker:test --build-arg SANDBOX_IMAGE=cstp-judge-sandbox:test .
  python3 scripts/measure.py [제출 수] [동시 처리 수...]
"""
import json
import pathlib
import subprocess
import sys
import time

NET, REDIS, WORKER = "cstp-judge-measure", "cstp-judge-measure-redis", "cstp-judge-measure-worker"


def docker(*args, stdin=None):
    done = subprocess.run(["docker", *args], input=stdin, capture_output=True, text=True)
    if done.returncode:
        sys.exit(done.stderr)
    return done.stdout.strip()


def redis(*args, stdin=None):
    return docker("exec", "-i", REDIS, "redis-cli", *args, stdin=stdin)


def wait_events(count):
    deadline = time.time() + 300
    while int(redis("LLEN", "judge:events")) < count:
        if time.time() > deadline:
            sys.exit("시간 안에 끝나지 않았습니다.\n" + docker("logs", WORKER))
        time.sleep(0.05)


def submit(sample, number):
    cases = [{"testCaseId": i, "input": c["input"], "expectedOutput": c["expectedOutput"]}
             for i, c in enumerate(sample["testCases"], 1)]
    job = {"version": 1, "jobId": f"measure-{number}", "submissionId": number, "language": "C",
           "code": sample["solution"], "timeLimitMs": sample["timeLimitMs"],
           "memoryLimitMb": sample["memoryLimitMb"], "testCases": cases}
    redis("-x", "LPUSH", "judge:jobs", stdin=json.dumps(job))


def measure(sample, jobs, concurrency):
    redis("FLUSHALL")
    docker("run", "-d", "--name", WORKER, "--label", "cstp-judge=measure", "--network", NET,
           "--security-opt", "no-new-privileges", "-v", "/var/run/docker.sock:/var/run/docker.sock",
           "-e", f"REDIS_HOST={REDIS}", "-e", f"JUDGE_CONCURRENCY={concurrency}",
           "-e", "JUDGE_WORKER_ID=measure", "cstp-judge-worker:test")
    try:
        submit(sample, 0)  # JVM 기동과 첫 실행은 재지 않는다.
        wait_events(2)
        begin = time.time()
        for n in range(1, jobs + 1):
            submit(sample, n)
        wait_events(2 + 2 * jobs)
        total = time.time() - begin
        events = [json.loads(e) for e in redis("LRANGE", "judge:events", "0", "-1").splitlines()]
        accepted = sum(e["verdict"] == "ACCEPTED" for e in events)
        if accepted != jobs + 1:
            sys.exit(f"ACCEPTED 가 아닌 결과가 있습니다: {accepted - 1}/{jobs}")
        print(f"| {concurrency} | {total:.1f}초 | {total / jobs:.2f}초 | {total / jobs * concurrency:.2f}초 |", flush=True)
    finally:
        docker("stop", WORKER)
        docker("rm", WORKER)


def main():
    jobs = int(sys.argv[1]) if len(sys.argv) > 1 else 10
    levels = [int(a) for a in sys.argv[2:]] or [1, 2, 4]
    sample = json.loads(pathlib.Path(__file__).parent.parent.joinpath("samples/c/03-grade.json").read_text())
    docker("network", "create", NET, "--label", "cstp-judge=measure")
    docker("run", "-d", "--name", REDIS, "--label", "cstp-judge=measure", "--network", NET, "redis:7-alpine")
    print(f"| 동시 처리 | {jobs}건 전체 | 1건당 처리량 | 제출 하나의 평균 채점 시간 |\n|---|---|---|---|")
    try:
        for level in levels:
            measure(sample, jobs, level)
    finally:
        docker("rm", "-f", REDIS)
        docker("network", "rm", NET)


if __name__ == "__main__":
    main()
