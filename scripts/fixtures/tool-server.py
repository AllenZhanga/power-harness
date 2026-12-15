#!/usr/bin/env python3
"""Isolated TLS business/model contract fixture. No credentials are logged or stored."""

import base64, hashlib, http.server, json, ssl, threading, time, urllib.parse, urllib.request

records, contexts, model_requests = {}, [], []
lock = threading.Lock()


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def json(self, value, status=200):
        raw = json.dumps(value, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        path = urllib.parse.urlsplit(self.path)
        if path.path == "/tool-contexts":
            with lock:
                self.json({"items": list(contexts)})
        elif path.path == "/model-requests":
            with lock:
                self.json({"items": list(model_requests)})
        else:
            self.capture_context()
            self.json({"query": urllib.parse.parse_qs(path.query)})

    def capture_context(self):
        header = self.headers.get("X-Iris-Execution-Context", "")
        if not header:
            return None
        try:
            value = json.loads(
                base64.urlsafe_b64decode(header + "=" * (-len(header) % 4))
            )
            with lock:
                contexts.append({"path": self.path, "context": value})
            return value
        except Exception:
            return None

    def do_POST(self):
        raw = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        if self.path == "/relay/v1/chat/completions":
            return self.relay(raw)
        if self.path == "/v1/audio/transcriptions":
            if b'name="model"' not in raw or b'name="file"' not in raw:
                return self.json({"error": "invalid multipart"}, 400)
            return self.json({"text": "私有语音转写验收", "duration": 1.2})
        args = json.loads(raw)
        if self.path == "/v1/chat/completions":
            return self.model(args)
        context = self.capture_context()
        if self.path == "/inspect-context":
            digest = hashlib.sha256(
                json.dumps(
                    context, sort_keys=True, ensure_ascii=False, separators=(",", ":")
                ).encode()
            ).hexdigest()
            return self.json(
                {"received": context is not None, "context_sha256": digest}
            )
        key = self.headers.get("Idempotency-Key", "")
        with lock:
            entry = records.setdefault(
                key,
                {
                    "ticket_id": "TEST-HTTP-"
                    + hashlib.sha256(key.encode()).hexdigest()[:10],
                    "environment": "sandbox",
                    "requests": 0,
                },
            )
            entry["requests"] += 1
            result = dict(entry)
        self.json(result)

    def model(self, body):
        with lock:
            model_requests.append(
                {
                    "body": body,
                    "has_authorization": bool(self.headers.get("Authorization")),
                }
            )
        name = body.get("model", "")
        if name == "fixture-error":
            return self.json(
                {"error": {"message": "PRIVATE_MODEL_ERROR_SHOULD_NOT_LEAK"}}, 400
            )
        if name == "fixture-review":
            candidate = body["messages"][-1]["content"]
            message = {
                "role": "assistant",
                "tool_calls": [
                    {
                        "id": "review",
                        "type": "function",
                        "function": {
                            "name": "review_reply",
                            "arguments": json.dumps(
                                {
                                    "decision": (
                                        "block"
                                        if "BLOCK_THIS" in candidate
                                        else "allow"
                                    )
                                }
                            ),
                        },
                    }
                ],
            }
        elif name == "fixture-tools" and not any(
            m.get("role") == "tool" for m in body["messages"]
        ):
            function = next(
                t["function"]["name"]
                for t in body.get("tools", [])
                if t["function"]["name"].startswith("inspect_")
            )
            message = {
                "role": "assistant",
                "tool_calls": [
                    {
                        "id": "private-tool",
                        "type": "function",
                        "function": {
                            "name": function,
                            "arguments": json.dumps(
                                {
                                    "value": "from-model",
                                    "execution_context": {"app_id": "model-spoof"},
                                }
                            ),
                        },
                    }
                ],
            }
        else:
            text = (
                '{"verified":true}'
                if body.get("response_format") or name == "fixture-json-prompt"
                else "私有模型真实协议回复"
            )
            if name == "fixture-block":
                text = "BLOCK_THIS"
            if name == "fixture-image":
                text = "已收到图片"
            message = {"role": "assistant", "content": text}
        finish = "tool_calls" if message.get("tool_calls") else "stop"
        if name == "fixture-truncated":
            finish = "length"
        if not body.get("stream"):
            return self.json(
                {
                    "choices": [
                        {"index": 0, "message": message, "finish_reason": finish}
                    ],
                    "usage": {"total_tokens": 6},
                }
            )
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        if message.get("tool_calls"):
            call = dict(message["tool_calls"][0], index=0)
            self.frame({"choices": [{"index": 0, "delta": {"tool_calls": [call]}}]})
        else:
            content = message["content"]
            for i in range(0, len(content), 3):
                self.frame(
                    {
                        "choices": [
                            {"index": 0, "delta": {"content": content[i : i + 3]}}
                        ]
                    }
                )
                time.sleep(0.08)
        self.frame(
            {
                "choices": [{"index": 0, "delta": {}, "finish_reason": finish}],
                "usage": {"total_tokens": 6},
            }
        )
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

    def frame(self, value):
        self.wfile.write(
            ("data: " + json.dumps(value, ensure_ascii=False) + "\n\n").encode()
        )
        self.wfile.flush()

    def relay(self, raw):
        # Real-provider verification only: the destination is fixed, never selected by model input.
        headers = {
            "Content-Type": "application/json",
            "Authorization": self.headers.get("Authorization", ""),
        }
        request = urllib.request.Request(
            "https://api.deepseek.com/v1/chat/completions", data=raw, headers=headers
        )
        try:
            with urllib.request.urlopen(request, timeout=90) as response:
                self.send_response(200)
                self.send_header(
                    "Content-Type",
                    response.headers.get("Content-Type", "application/json"),
                )
                self.end_headers()
                if json.loads(raw).get("stream"):
                    for line in response:
                        self.wfile.write(line)
                        self.wfile.flush()
                else:
                    self.wfile.write(response.read())
        except Exception:
            # Never expose upstream credentials or request bodies in errors.
            self.close_connection = True


server = http.server.ThreadingHTTPServer(("0.0.0.0", 8443), Handler)
context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
context.load_cert_chain("/fixture/cert.pem", "/fixture/key.pem")
server.socket = context.wrap_socket(server.socket, server_side=True)
server.serve_forever()
