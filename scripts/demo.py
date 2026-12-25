"""Run the v1 browser demo on loopback with disposable containers."""
import argparse
import http.client
import mimetypes
import os
from pathlib import Path
import secrets
import socket
import ssl
import subprocess as sp
import sys
import tempfile
import time
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
HOST = "127.0.0.1"
WEB = ROOT / "web"


class Demo(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.headers.get("Host") != self.server.address:
            return self.send_error(400)
        path = urlsplit(self.path).path
        if path.startswith("/api/v1/"):
            return self.api()
        file = (WEB / (path.lstrip("/") or "demo.html")).resolve()
        if WEB not in file.parents or not file.is_file() or file.suffix not in {
                ".js", ".css", ".html", ".svg", ".png", ".jpg", ".ico", ".json"}:
            return self.send_error(404)
        body = file.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", mimetypes.guess_type(file)[0])
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    do_POST = do_PUT = do_PATCH = do_DELETE = do_GET

    def api(self):
        size = int(self.headers.get("Content-Length", 0))
        if size > 640 * 1024:
            return self.send_error(413)
        forward = ("Authorization", "Cookie", "Content-Type", "Origin", "X-CSRF-Token",
                   "Idempotency-Key", "X-Correlation-Id", "Accept")
        headers = {key: self.headers[key] for key in forward if key in self.headers}
        conn = http.client.HTTPConnection(HOST, self.server.backend, timeout=30)
        try:
            conn.request(self.command, self.path, self.rfile.read(size), headers)
            response = conn.getresponse()
            self.send_response(response.status)
            for key, value in response.getheaders():
                if key.lower() not in ("connection", "transfer-encoding", "date", "server"):
                    self.send_header(key, value)
            self.end_headers()
            self.wfile.write(response.read())
        finally:
            conn.close()

    def log_message(self, *args):
        # Keep private queries and contact data out of the demo log.
        pass


def container(stack, image, port, **env):
    command = ["docker", "run", "--pull=never", "--rm", "-d", "-p", f"{HOST}::{port}"]
    for key in env:
        command.extend(["-e", key])
    cid = sp.check_output(command + [image], env={**os.environ, **env}, text=True).strip()
    stack.callback(sp.run, ["docker", "stop", "-t", "3", cid])
    return sp.check_output(["docker", "port", cid, str(port)], text=True).strip().split(":")[-1]


def serve(port, state):
    with ExitStack() as stack:
        server = stack.enter_context(ThreadingHTTPServer((HOST, port), Demo))
        server.address = f"{HOST}:{port}"
        java_home = Path.home() / ".local/jdks/temurin-21/Contents/Home"
        if java_home.exists():
            os.environ.setdefault("JAVA_HOME", str(java_home))
        sp.run(["./mvnw", "-o", "-B", "-DskipTests", "-pl", "marketplace-app", "-am", "package"], check=True)
        keys = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        sp.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "7",
                "-subj", f"/CN={HOST}", "-addext", f"subjectAltName=IP:{HOST}",
                "-keyout", "tls.key", "-out", "tls.crt"], cwd=keys, check=True)
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(keys / "tls.crt", keys / "tls.key")
        server.socket = tls.wrap_socket(server.socket, server_side=True)
        sp.run(["openssl", "genpkey", "-algorithm", "RSA", "-out", "private.pem"], cwd=keys, check=True)
        sp.run(["openssl", "pkey", "-in", "private.pem", "-pubout", "-out", "public.pem"], cwd=keys, check=True)
        password, access, secret = (secrets.token_hex(20) for _ in range(3))
        pg = container(stack, "postgres:17", 5432, POSTGRES_PASSWORD=password)
        redis = container(stack, "redis:7.4", 6379)
        s3 = container(stack, "chrislusf/seaweedfs:4.59", 8333, AWS_ACCESS_KEY_ID=access,
                       AWS_SECRET_ACCESS_KEY=secret, S3_BUCKET="demo-photos", WEED_ADMIN_PASSWORD=password)
        with socket.socket() as sock:
            sock.bind((HOST, 0))
            server.backend = sock.getsockname()[1]
        # Run outside the checkout without inheriting real service settings.
        env = dict(PATH=os.environ["PATH"], HOME=str(Path.home()),
                   SPRING_DATASOURCE_URL=f"jdbc:postgresql://{HOST}:{pg}/postgres",
                   SPRING_DATASOURCE_USERNAME="postgres", SPRING_DATASOURCE_PASSWORD=password,
                   MARKETPLACE_AUTH_ORIGIN="https://" + server.address,
                   MARKETPLACE_AUTH_PRIVATE_KEY=(keys / "private.pem").as_uri(),
                   MARKETPLACE_AUTH_PUBLIC_KEY=(keys / "public.pem").as_uri(),
                   MARKETPLACE_AUTH_REDIS_ADDRESS=f"redis://{HOST}:{redis}",
                   MARKETPLACE_STORAGE_ENDPOINT=f"http://{HOST}:{s3}", MARKETPLACE_STORAGE_BUCKET="demo-photos",
                   MARKETPLACE_STORAGE_ACCESS_KEY=access, MARKETPLACE_STORAGE_SECRET_KEY=secret)
        java = Path(os.environ["JAVA_HOME"]) / "bin/java" if "JAVA_HOME" in os.environ else "java"
        jar = next(ROOT.glob("marketplace-app/target/marketplace-app-*.jar"))
        # Resolve the local database directly even on machines with a system SOCKS proxy.
        command = [java, "-DsocksNonProxyHosts=127.0.0.1|localhost", "-jar", jar,
                   f"--server.address={HOST}", f"--server.port={server.backend}"]
        app = stack.enter_context(sp.Popen(command, env=env, cwd=keys))
        stack.callback(app.terminate)
        server.timeout = 0.5
        while not (state / "stop").exists():
            if app.poll() is not None:
                raise SystemExit("Backend exited")
            if not (state / "ready").exists():
                try:
                    conn = http.client.HTTPConnection(HOST, server.backend, timeout=2)
                    conn.request("GET", "/api/v1/categories")
                    if conn.getresponse().status == 200:
                        (state / "ready").touch()
                except OSError:
                    time.sleep(0.3)
                finally:
                    conn.close()
            else:
                server.handle_request()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["start", "stop", "serve"], nargs="?", default="start")
    parser.add_argument("--port", type=int, default=18443)
    args = parser.parse_args()
    os.chdir(ROOT)
    state = ROOT / "target" / f"demo-{args.port}"
    log = state / "demo.log"
    running = state / "running"
    ready = state / "ready"
    stop = state / "stop"
    if args.command == "serve":
        try:
            serve(args.port, state)
        finally:
            ready.unlink(missing_ok=True)
            running.unlink(missing_ok=True)
        return
    if args.command == "stop":
        if running.exists():
            stop.touch()
        for _ in range(120):
            if not running.exists():
                print("Stopped")
                return
            time.sleep(0.25)
        raise SystemExit(f"Still stopping. See {log}")
    state.mkdir(parents=True, exist_ok=True)
    if not running.exists():
        running.touch(exist_ok=False)
        stop.unlink(missing_ok=True)
        with log.open("w") as output:
            sp.Popen([sys.executable, __file__, "serve", "--port", str(args.port)],
                     stdin=sp.DEVNULL, stdout=output, stderr=sp.STDOUT, start_new_session=True)
    for _ in range(360):
        if ready.exists():
            print(f"https://{HOST}:{args.port}/")
            return
        if not running.exists():
            break
        time.sleep(0.5)
    raise SystemExit(f"Not ready. See {log}")


if __name__ == "__main__":
    main()
