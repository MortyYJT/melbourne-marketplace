#!/usr/bin/env python3
"""Build current packaged JARs into a temporary, infra-free server-lite Compose project."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[2]
SERVICES = ("gateway", "user", "listing", "trade")


def main():
    nonce = uuid.uuid4().hex[:8]
    project = "compat-lite-" + nonce
    edge = project + "-edge"
    env = {**os.environ, "EDGE_NETWORK": edge, "RELEASE_ID": "compat", "IMAGE_TAG": nonce}
    with tempfile.TemporaryDirectory(prefix="marketplace-compat-") as temporary:
        staging = Path(temporary)
        (staging / "deploy").mkdir()
        for name in ("compose.server-lite.yaml", "Dockerfile.runtime", "nginx.conf"):
            shutil.copyfile(ROOT / "deploy" / name, staging / "deploy" / name)
        shutil.copytree(ROOT / "web", staging / "web")
        jars = staging / "deploy/jars"
        jars.mkdir(exist_ok=True)
        for service in SERVICES:
            module = "marketplace-" + service
            jar = ROOT / module / "target" / f"{module}-0.1.0-SNAPSHOT.jar"
            with zipfile.ZipFile(jar) as archive:
                assert not any("nacos" in name.lower() or "CompatibilityController" in name
                               for name in archive.namelist()), module
            shutil.copyfile(jar, jars / f"{module}.jar")
        compose = ["docker", "compose", "-p", project, "-f", str(staging / "deploy/compose.server-lite.yaml")]
        subprocess.run(["docker", "network", "create", edge], check=True)
        try:
            subprocess.run([*compose, "up", "--build", "-d"], env=env, check=True)
            deadline = time.monotonic() + 90
            while time.monotonic() < deadline:
                response = subprocess.run([*compose, "exec", "-T", "web", "wget", "-qO-",
                                           "http://localhost/api/v1/health"], env=env, capture_output=True, text=True)
                if response.returncode == 0:
                    health = json.loads(response.stdout)
                    if health["status"] == "UP" and all(s["status"] == "UP" for s in health["services"].values()):
                        print("COMPAT PASS: unchanged server-lite stack, no infra/profile, " + json.dumps(health), flush=True)
                        return
                time.sleep(1)
            raise AssertionError("Server-lite services did not become healthy within 90 seconds")
        finally:
            subprocess.run([*compose, "down"], env=env, check=True)
            subprocess.run(["docker", "network", "rm", edge], check=True)


if __name__ == "__main__":
    main()
