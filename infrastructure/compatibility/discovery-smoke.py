#!/usr/bin/env python3
"""Run real service entry points using their test classpaths and the compat profile."""
import json
import os
from pathlib import Path
import subprocess
import time
from urllib.error import URLError
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[2]
NACOS = os.environ.get("NACOS_ADDR", "127.0.0.1:8848")


def wait_json(url, predicate, timeout=90):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            with urlopen(url, timeout=2) as response:
                data = json.load(response)
            if predicate(data):
                return data
        except (URLError, TimeoutError):
            pass  # HTTP listeners, registration and gateway route caches start asynchronously.
        time.sleep(1)
    raise AssertionError(f"Timed out waiting for {url}")


def main():
    # install makes the reactor's common artifact available to dependency:build-classpath.
    subprocess.run(["./mvnw", "-B", "-DskipTests", "install"], cwd=ROOT, check=True)
    subprocess.run(["./mvnw", "-B", "-pl", "marketplace-user,marketplace-listing,marketplace-gateway",
                    "dependency:build-classpath", "-Dmdep.includeScope=test",
                    "-Dmdep.outputFile=target/compat-classpath.txt"], cwd=ROOT, check=True)
    processes = []
    logs = []
    try:
        for service, port in [("user", 19081), ("listing", 19082), ("gateway", 19080)]:
            module = ROOT / f"marketplace-{service}"
            classpath = os.pathsep.join([str(module / "target/test-classes"),
                                        str(module / "target/classes"),
                                        (module / "target/compat-classpath.txt").read_text().strip()])
            log = (module / "target/compat-smoke.log").open("w")
            logs.append(log)
            processes.append(subprocess.Popen([
                "java", "-Xms64m", "-Xmx256m", "-XX:ActiveProcessorCount=2", "-cp", classpath,
                f"com.melbournemarketplace.{service}.{service.title()}Application",
                "--spring.profiles.active=compat", f"--server.port={port}"],
                cwd=ROOT, stdout=log, stderr=subprocess.STDOUT))
        for service, port in [("user", 19081), ("listing", 19082)]:
            url = f"http://{NACOS}/nacos/v1/ns/instance/list?serviceName=marketplace-{service}&healthyOnly=true"
            registered = wait_json(url, lambda data: any(
                host["port"] == port and host["healthy"] for host in data["hosts"]))
            print(f"COMPAT PASS: Nacos marketplace-{service} healthy registration: {json.dumps(registered)}", flush=True)
        result = wait_json("http://127.0.0.1:19080/api/v1/users/compat",
                           lambda data: data == {"service": "marketplace-user", "probe": "nacos-lb"})
        print(f"COMPAT PASS: gateway /api/v1/users/compat -> lb://marketplace-user: {json.dumps(result)}", flush=True)
    finally:
        for process in processes:
            process.terminate()
        for process in processes:
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        for log in logs:
            log.close()


if __name__ == "__main__":
    main()
