#!/usr/bin/env python3
"""Disposable tmpfs MySQL, Redis, and local server fixture for Community Edition tests."""

import contextlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import http.cookiejar
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import threading
import time
from urllib.error import HTTPError
import urllib.request
import uuid

sys.dont_write_bytecode = True

ROOT = Path(__file__).resolve().parents[1]


def docker(*args):
    return subprocess.check_output(
        [str(ROOT / "scripts/docker.sh"), *args], text=True
    ).strip()


@contextlib.contextmanager
def fixture(name, mount, port, *args):
    print("fixture", name, flush=True)
    docker(
        "run",
        "--rm",
        "-d",
        "--name",
        name,
        "--tmpfs",
        mount,
        "-p",
        f"127.0.0.1::{port}",
        *args,
    )
    try:
        yield docker("port", name, str(port) + "/tcp").split(":")[-1]
    finally:
        docker("stop", "--time", "5", name)
        for _ in range(30):
            if not docker(
                "ps", "-a", "--filter", f"name=^/{name}$", "--format", "{{.Names}}"
            ):
                break
            time.sleep(0.2)
        else:
            raise RuntimeError("Temporary container still present " + name)


@contextlib.contextmanager
def start(folder, mysql, redis, password, edition="lite", overrides=None):
    path = folder / "server.log"
    env = dict(
        os.environ,
        IRIS_MYSQL_URL=f"jdbc:mysql://127.0.0.1:{mysql}/iris?useSSL=false&serverTimezone=UTC&characterEncoding=UTF-8",
        IRIS_MYSQL_PASSWORD=password,
        IRIS_MYSQL_USER="iris",
        IRIS_REDIS_HOST="127.0.0.1",
        IRIS_REDIS_PORT=redis,
        IRIS_REDIS_PASSWORD=password,
        IRIS_PORT="0",
        IRIS_SECRETS_DIR=str(folder),
        IRIS_MEDIA_DIR=str(folder / "media"),
        IRIS_KNOWLEDGE_INDEX_DIR=str(folder / "index"),
        IRIS_EDITION="lite",
        IRIS_MODEL_ALLOWED_ENDPOINTS="https://model.invalid/v1",
        IRIS_RUN_WAIT_SECONDS="15",
        IRIS_SECURE_COOKIE="false",
    )
    env.update(overrides or {})
    with path.open("w") as log:
        proc = subprocess.Popen(
            [
                "java",
                "-Xmx640m",
                "-Dserver.address=127.0.0.1",
                "-jar",
                str(ROOT / "iris-server/target/iris-server-0.1.0-SNAPSHOT.jar"),
            ],
            cwd=folder,
            env=env,
            stdout=log,
            stderr=subprocess.STDOUT,
        )
        try:
            for _ in range(150):
                match = re.search("Tomcat started on port (\\d+)", path.read_text())
                if match:
                    time.sleep(1)
                    yield "http://127.0.0.1:" + match[1]
                    return
                if proc.poll() is not None:
                    break
                time.sleep(0.3)
            raise RuntimeError("server startup failed")
        except Exception:
            print(
                "\n".join(
                    s
                    for s in path.read_text().splitlines()
                    if "Message" in s or "ERROR" in s or "Caused by:" in s
                )[-2200:]
            )
            raise
        finally:
            proc.terminate()
            try:
                proc.wait(12)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


class Client:
    def __init__(self, url, password=None, tenant="default", username="admin"):
        self.url = url
        self.connection = urllib.request.build_opener(
            urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar())
        )
        self.csrf = ""
        if password:
            self.login(password, tenant, username)

    def login(self, password, tenant, username):
        self.session = self.call(
            "/auth/login", dict(tenant=tenant, username=username, password=password)
        )
        self.csrf = self.session["csrf_token"]

    def call(
        self, path, data=None, status=200, method=None, key=None, idem=None, extra=None
    ):
        headers = {
            "Content-Type": "application/json",
            "X-CSRF-Token": self.csrf,
            "Idempotency-Key": idem or uuid.uuid4().hex,
        }
        headers.update(extra or {})
        if key:
            headers["Authorization"] = "Bearer " + key
        req = urllib.request.Request(
            self.url + ("/api/v1" if key else "/admin/v1") + path,
            data=(
                data
                if data is None or isinstance(data, bytes)
                else json.dumps(data).encode()
            ),
            headers=headers,
            method=method,
        )
        try:
            res = self.connection.open(req, timeout=25)
        except HTTPError as error:
            res = error
        with res:
            result = json.load(res)
            assert res.status in (status if isinstance(status, tuple) else (status,)), (
                path,
                status,
                res.status,
                result.get("error"),
            )
            return result


def publish(admin, kind, name, document):
    config = admin.call("/configs", dict(kind=kind, config_key=name, name=name))
    versions = "/configs/" + config["id"] + "/versions"
    version = admin.call(versions, dict(document=document, version_key="1.0"))
    print("published fixture", config["id"], version["id"])
    path = versions + "/" + version["id"]
    validation = admin.call(path + "/validate", {})
    assert validation["valid"], validation
    admin.call(
        path + "/publish",
        dict(
            expected_version=version["version"], validated_digest=validation["digest"]
        ),
    )


def mock_agent(admin):
    publish(admin, "model", "mock", dict(provider="mock", model_id="mock"))
    publish(admin, "agent", "mock-agent", dict(model="mock"))


@contextlib.contextmanager
def retrieval_provider():
    calls = []

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            calls.append(self.path)
            if self.path == "/embeddings":
                reply = dict(
                    data=[
                        dict(index=i, embedding=[0.6, 0.8])
                        for i, _ in enumerate(body["input"])
                    ],
                    usage=dict(total_tokens=3),
                )
            else:
                assert self.path == "/reranks"
                reply = dict(
                    results=[
                        dict(index=i, relevance_score=0.85)
                        for i, _ in enumerate(body["documents"])
                    ],
                    usage=dict(total_tokens=2),
                )
            raw = json.dumps(reply).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(raw)

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield "http://127.0.0.1:" + str(server.server_port), calls
        finally:
            server.shutdown()
            thread.join()


@contextlib.contextmanager
def environment():
    token = "iris-test-" + uuid.uuid4().hex[:10]
    password = secrets.token_urlsafe(18) + "A1!"
    with tempfile.TemporaryDirectory(prefix=token + "-") as tmp, fixture(
        token + "-db",
        "/var/lib/mysql",
        3306,
        "-e",
        "MYSQL_RANDOM_ROOT_PASSWORD=yes",
        "-e",
        "MYSQL_DATABASE=iris",
        "-e",
        "MYSQL_USER=iris",
        "-e",
        "MYSQL_PASSWORD=" + password,
        "mysql:5.7.44",
        "--character-set-server=utf8mb4",
        "--collation-server=utf8mb4_unicode_ci",
    ) as mysql, fixture(
        token + "-cache",
        "/data",
        6379,
        "redis:7.4.2-alpine",
        "redis-server",
        "--requirepass",
        password,
    ) as redis:
        folder = Path(tmp)
        print("temp", folder)
        for name, value in [
            ("admin-password", password),
            ("encryption-key", secrets.token_urlsafe(48)),
            ("iris-api-key", "iris_dev_" + secrets.token_urlsafe(32)),
            ("deepseek-api-key", "fixture"),
        ]:
            (folder / name).write_text(value)
        for _ in range(60):
            if (
                docker(
                    "exec",
                    token + "-db",
                    "sh",
                    "-c",
                    'MYSQL_PWD=$MYSQL_PASSWORD mysql -h127.0.0.1 -uiris iris -N -e "SELECT 1" 2>/dev/null || true',
                )
                == "1"
            ):
                break
            time.sleep(1)
        yield folder, mysql, redis, password
    assert not folder.exists()
    print("verified cleanup", token)
