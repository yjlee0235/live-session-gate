#!/usr/bin/env python3
"""Run isolated, resource-limited local benchmarks. Requires Python 3.9+ and Docker Compose."""
import argparse
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import statistics
import subprocess
import sys
import uuid

ROOT = Path(__file__).resolve().parents[1]
LIMITS = {"app": (2, 1024), "mysql": (1, 1024), "redis": (0.5, 256), "k6": (1, 512)}


def duration(value):
    match = re.fullmatch(r"([1-9][0-9]*)(s|m)", value)
    if not match or int(match[1]) * (60 if match[2] == "m" else 1) > 3600:
        raise argparse.ArgumentTypeError("1s부터 60m까지 정수 초/분으로 지정하세요.")
    return value


def seconds(value):
    return int(value[:-1]) * (60 if value[-1] == "m" else 1)


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n")


def host_cpu():
    if platform.system() == "Darwin":
        return capture(["sysctl", "-n", "machdep.cpu.brand_string"])
    path = Path("/proc/cpuinfo")
    if path.exists():
        for line in path.read_text().splitlines():
            if line.startswith("model name"):
                return line.split(":", 1)[1].strip()
    return platform.processor() or platform.machine()


def capture(args, env=None):
    return subprocess.check_output(args, cwd=ROOT, env=env, text=True, timeout=60).strip()


def run(args, log, env, timeout=600, check=True):
    with log.open("a") as stream:
        result = subprocess.run(args, cwd=ROOT, env=env, stdout=stream,
                                stderr=subprocess.STDOUT, timeout=timeout)
    if check and result.returncode:
        raise RuntimeError(f"명령 실패 ({result.returncode}): {log}")
    return result.returncode


def container_record(name):
    item = json.loads(capture(["docker", "inspect", name]))[0]
    config = item["HostConfig"]
    image = json.loads(capture(["docker", "image", "inspect", item["Image"]]))[0]
    return {"image_id": item["Image"], "image_digests": image.get("RepoDigests", []),
            "architecture": image["Architecture"], "os": image["Os"],
            "cpus": config["NanoCpus"] / 1e9, "memory_bytes": config["Memory"],
            "memory_swap_bytes": config["MemorySwap"],
            "oom_killed": item["State"]["OOMKilled"], "status": item["State"]["Status"]}


def verify_limit(service, record):
    cpus, mib = LIMITS[service]
    if (record["cpus"] != cpus or record["memory_bytes"] != mib * 1024**2 or
            record["memory_swap_bytes"] != mib * 1024**2 or record["oom_killed"]):
        raise RuntimeError(f"자원 한도 미적용 또는 OOM: {service}: {record}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scenario", choices=["cache", "sessions"])
    parser.add_argument("--mode", choices=["protected", "naive"], default="protected",
                        help="cache는 캐시 보호 기법, sessions는 Lua/naive 리미터를 선택")
    parser.add_argument("--runs", type=int, choices=range(1, 11), default=3, metavar="1..10")
    parser.add_argument("--rate", type=int, default=80, help="cache: 초당 요청 수 (기본 80)")
    parser.add_argument("--vus", type=int, default=20, help="sessions: 동시 요청 수 (기본 20)")
    parser.add_argument("--duration", type=duration, default="15s", help="cache: 측정 시간 (기본 15s)")
    parser.add_argument("--warmup", type=duration, default="10s", help="워밍업 시간 (기본 10s)")
    parser.add_argument("--prewarm", action="store_true")
    args = parser.parse_args()
    if not 1 <= args.rate <= 1000 or not 1 <= args.vus <= 200:
        parser.error("rate는 1..1000, vus는 1..200 범위입니다.")
    if args.prewarm and args.scenario != "cache":
        parser.error("--prewarm은 cache 시나리오에서만 사용합니다.")
    if args.scenario == "sessions" and (args.rate != 80 or args.duration != "15s"):
        parser.error("--rate와 --duration은 cache 시나리오용입니다.")
    if args.scenario == "cache" and args.vus != 20:
        parser.error("--vus는 sessions 시나리오용입니다.")
    info = json.loads(capture(["docker", "info", "--format", "{{json .}}"] ))
    if info["NCPU"] < 6 or info["MemTotal"] < 4 * 1024**3:
        parser.error("Docker에 CPU 6개 이상, 메모리 4 GiB 이상을 할당하세요.")

    base = ROOT / "metrics-raw" / "load-test"
    base.mkdir(parents=True, exist_ok=True)
    lock = base / ".lock"
    try:
        lock.mkdir()
    except FileExistsError:
        parser.error(f"다른 실험이 실행 중입니다. 강제 종료 뒤라면 실행 여부 확인 후 {lock}를 삭제하세요.")
    project = "lsg-bench-" + uuid.uuid4().hex[:12]
    stamp = dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    output = base / f"{stamp}-{project}"
    output.mkdir()
    empty_env = output / "empty.env"
    empty_env.touch()
    env = dict(os.environ, BENCH_OUTPUT_DIR=str(output),
               BENCH_UID=str(getattr(os, "getuid", lambda: 1000)()),
               BENCH_GID=str(getattr(os, "getgid", lambda: 1000)()),
               BENCH_LIMITER="naive" if args.scenario == "sessions" and args.mode == "naive" else "lua",
               BENCH_CACHE_PROTECTION="false" if args.scenario == "cache" and args.mode == "naive" else "true")
    compose = ["docker", "compose", "--env-file", str(empty_env), "-f",
               str(ROOT / "compose.load-test.yml"), "-p", project]
    records = []
    success = False
    print(f"결과: {output}", flush=True)

    def clean(log):
        run(compose + ["down", "--volumes", "--remove-orphans", "--timeout", "10"],
            log, env, timeout=120)

    def phase(folder, name, script, extra=(), timeout=180):
        container = f"{project}-{name}"
        try:
            code = run(compose + ["run", "--name", container, "--no-deps", "-T", "k6", "run"] +
                       list(extra) + [script], folder / f"{name}.log", env, timeout, check=False)
            record = container_record(container)
            write_json(folder / f"{name}-container.json", record)
            verify_limit("k6", record)
            if code:
                raise RuntimeError(f"{name} 실패 ({code}): {folder / (name + '.log')}")
        finally:
            run(["docker", "rm", "-f", container], folder / "cleanup.log", env, check=False)

    try:
        write_json(output / "environment.json", {
            "started_utc": stamp, "project": project, "arguments": vars(args),
            "git_commit": capture(["git", "rev-parse", "HEAD"]),
            "git_dirty": bool(capture(["git", "status", "--porcelain"])),
            "host": {"os": platform.system(), "release": platform.release(),
                     "machine": platform.machine(), "cpu_model": host_cpu()},
            "input_sha256": {name: hashlib.sha256((ROOT / name).read_bytes()).hexdigest()
                             for name in ["compose.load-test.yml", "Dockerfile", "scripts/load-test.py",
                                          "k6/prepare.js", "k6/cache-stampede-spike.js", "k6/session-limit-race.js"]},
            "docker": {k: info.get(k) for k in ["NCPU", "MemTotal", "Architecture", "OSType", "ServerVersion", "OperatingSystem"]},
            "compose": capture(["docker", "compose", "version", "--short"]),
        })
        print("이미지 준비·앱 빌드", flush=True)
        run(compose + ["pull", "mysql", "redis", "k6"], output / "images.log", env)
        run(compose + ["build", "app"], output / "build.log", env)
        for index in range(1, args.runs + 1):
            folder = output / f"run-{index}"
            folder.mkdir()
            env["BENCH_OUTPUT_DIR"] = str(folder)
            print(f"[{index}/{args.runs}] 초기화 → 준비 확인 → 워밍업 → 측정", flush=True)
            write_json(folder / "compose.json", json.loads(capture(compose + ["config", "--format", "json"], env)))
            run(compose + ["up", "-d", "--wait", "--wait-timeout", "180", "mysql", "redis", "app"],
                folder / "startup.log", env, timeout=240)
            ready = ["-e", "PHASE=ready", "-e", f"EXPECTED_LIMITER={env['BENCH_LIMITER']}",
                     "-e", f"EXPECTED_PROTECTION={env['BENCH_CACHE_PROTECTION']}"]
            phase(folder, "ready", "k6/prepare.js", ready)
            phase(folder, "warmup", "k6/prepare.js", ["-e", f"SCENARIO={args.scenario}",
                  "-e", f"WARMUP={args.warmup}"], seconds(args.warmup) + 90)
            script = "cache-stampede-spike.js" if args.scenario == "cache" else "session-limit-race.js"
            options = ["-e", f"RATE={args.rate}", "-e", f"DURATION={args.duration}",
                       "-e", f"VUS={args.vus}", "-e", "LIMIT=2",
                       "-e", f"PREWARM={str(args.prewarm).lower()}",
                       "-e", f"INVALIDATE={str(not args.prewarm).lower()}"]
            phase(folder, "measurement", "k6/" + script, options, seconds(args.duration) + 90)
            containers = {}
            for service in ["app", "mysql", "redis"]:
                cid = capture(compose + ["ps", "-a", "-q", service], env)
                record = container_record(cid)
                verify_limit(service, record)
                if record["status"] != "running":
                    raise RuntimeError(f"서버가 종료됐습니다: {service}")
                containers[service] = record
            write_json(folder / "containers.json", containers)
            data = json.loads((folder / (script[:-3] + "-summary.json")).read_text())
            records.append(data["compact"])
            print(json.dumps(data["compact"], ensure_ascii=False), flush=True)
            run(compose + ["logs", "--no-color"], folder / "services.log", env)
            clean(folder / "cleanup.log")
        aggregate = {"arguments": vars(args), "runs": records, "medians": {}}
        for key in records[0]:
            values = [r.get(key) for r in records]
            if all(isinstance(v, (int, float)) and not isinstance(v, bool) for v in values):
                aggregate["medians"][key] = statistics.median(values)
        if args.scenario == "cache" and any(r["request_count"] < 1000 for r in records):
            for key in ["p95_ms", "p99_ms"]:
                aggregate["medians"].pop(key, None)
            aggregate["note"] = "표본 1,000건 미만: 지연 백분위 중앙값 생략"
        write_json(output / "summary.json", aggregate)
        success = True
    finally:
        try:
            run(compose + ["logs", "--no-color"], output / "final-services.log", env, check=False)
            clean(output / "cleanup.log")
        except BaseException:
            success = False
            raise
        finally:
            write_json(output / "status.json", {"success": success})
            lock.rmdir()
    print(f"완료: {output / 'summary.json'}", flush=True)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("실험을 중단했습니다. 정리 결과는 cleanup.log를 확인하세요.", file=sys.stderr)
        sys.exit(130)
    except (RuntimeError, subprocess.SubprocessError, OSError, ValueError) as error:
        print(f"실험 실패: {error}", file=sys.stderr)
        sys.exit(1)
