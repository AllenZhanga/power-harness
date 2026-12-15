#!/usr/bin/env python3
"""Offline-model negative control against the packaged Iris API in a disposable workspace."""

import hashlib
from decimal import Decimal
from copy import deepcopy
import json
import runpy
import time
from pathlib import Path

import evaluate_agent as ev
import quality_suite as quality

fixture = runpy.run_path(str(Path(__file__).with_name("test_fixture.py")))
Client = fixture["Client"]


def invoke(client, key, session, step, agent="mock-agent"):
    request = {"messages": [step]}
    request.update({"session_id": session} if session else {"agent": agent})
    start = time.monotonic()
    output = client.call(
        "/runs", request, key=key, extra={"Prefer": "wait=15"}, status=(200, 202)
    )
    print("fixture", output["session_id"], output["run_id"], flush=True)
    assert output["status"] == "completed", output["status"]
    assert not session or output["session_id"] == session
    if agent == "mock-agent":
        assert output["reply"] == "Mock 已收到：" + step["content"]
    return output, time.monotonic() - start


def capture(folder, client, admin, key, case, agent="mock-agent"):
    turns = []
    name = case["name"]
    session = None
    for i, step in enumerate(case["steps"], 1):
        before = admin.call("/iam/usage")
        output, seconds = invoke(client, key, session, step, agent)
        after = admin.call("/iam/usage")
        # Only valid for this dedicated, sequential tenant with no other work.
        assert before["period"] == after["period"] and not after["reserved_tokens"]
        meter = {
            k: after[k] - before[k]
            for k in ("used_tokens", "estimated_tokens", "unpriced_tokens")
        }
        meter["tokens"] = meter.pop("used_tokens")
        meter["cost_cny"] = str(
            Decimal(str(after["used_cost"])) - Decimal(str(before["used_cost"]))
        )
        session = output["session_id"]
        path = "/runs/" + output["run_id"]
        detail = admin.call(path)
        rounds = admin.call(path + "/rounds")["items"]
        calls = [
            c["function"]["name"]
            for r in rounds
            for c in r["response_snapshot"].get("tool_calls", [])
        ]
        # Both controls have no write tools. No simulated business records exist.
        assert all(a["effect"] == "read" for a in detail["actions"])
        if agent == "mock-agent":
            assert not detail["actions"] and len(rounds) == 1 and not calls
        else:
            (task,) = detail["working_state"]["tasks"].values()
            assert task["subject"] == "a" and task["status"] == "needs_input"
            assert len(rounds) == 3
        trace = dict(detail=detail, rounds=rounds, applied_action_ids=[], meter=meter)
        turns.append(
            dict(
                turn=i,
                input=step,
                output=output,
                seconds=seconds,
                facts=detail["working_state"].get("facts", {}),
                calls=calls,
                prompt_version=detail["snapshot"]["config"]["agent"]["_version_id"],
            )
        )
        (folder / f"{name}-{i}-trace.json").write_text(json.dumps(trace))
    (folder / f"{name}.json").write_text(
        json.dumps(dict(name=name, session_id=session, turns=turns))
    )


def positive_control(folder, client, admin, suite, endpoint):
    app = admin.call(
        "/apps",
        dict(
            name="Quality",
            app_key="quality",
            allowed_agents=[],
            scopes=["knowledge:read", "runs:write", "runs:read"],
        ),
    )
    publish = fixture["publish"]
    for kind in ("embedding", "rerank"):
        publish(
            admin,
            "model",
            kind,
            dict(
                provider="openai-compatible-" + kind, model_id=kind, base_url=endpoint
            ),
        )
    kb = admin.call(
        "/knowledge",
        dict(
            name="fixture",
            embedding_model="embedding",
            rerank_model="rerank",
            app_ids=[app["id"]],
        ),
    )
    path = "/knowledge/" + kb["id"] + "/documents"
    data = (
        '--BOUNDARY\r\nContent-Disposition: form-data; name="file"; filename="area.txt"\r\nContent-Type: text/plain\r\n\r\n东区提供免费服务，西区未说明。\r\n--BOUNDARY--\r\n'
    ).encode()
    doc = admin.call(
        path, data, extra={"Content-Type": "multipart/form-data; boundary=BOUNDARY"}
    )
    revision = doc["pending_revision_id"]
    print("fixture", kb["id"], doc["id"], revision)
    for _ in range(120):
        if admin.call(path)["items"][0]["import_status"] == "ready":
            break
        time.sleep(0.1)
    else:
        raise AssertionError("document did not become ready")
    chunk = "chunk_" + hashlib.sha256((revision + ":0").encode()).hexdigest()[:32]

    def tool(name, args):
        return dict(
            type="function", function=dict(name=name, arguments=json.dumps(args))
        )

    script = [
        dict(
            role="assistant",
            tool_calls=[
                tool("search_knowledge", dict(query="东区免费服务")),
                tool("update_task", dict(subject="a", expected_version=0, goal="核实范围", status="needs_input", missing="西区依据")),
                tool(
                    "write_memory",
                    dict(updates=[dict(subject="a", key="area", value="西区")]),
                ),
            ],
        ),
        dict(role="assistant", content="资料只说明东区免费，西区尚无法确认。"),
    ]
    publish(admin, "model", "fixture-chat", dict(provider="mock", script=script))
    decision = dict(decision="allow", claim="fact", references=[chunk])
    review = dict(role="assistant", content=json.dumps(decision))
    publish(admin, "model", "fixture-review", dict(provider="mock", script=[review]))
    publish(
        admin,
        "agent",
        "fixture-agent",
        dict(
            model="fixture-chat",
            knowledge_bases=[kb["id"]],
            builtin_tools=["write_memory", "read_memory", "update_task"],
            guardrail=dict(enabled=True, require_evidence=True, model="fixture-review", instructions="核验证据"),
            instructions="{{memory}}",
        ),
    )
    admin.call(
        "/apps/" + app["id"],
        dict(
            name=app["name"],
            allowed_agents=["fixture-agent"],
            scopes=app["scopes"],
            quota=app["quota"],
            expected_version=app["version"],
        ),
        method="PATCH",
    )
    issued = admin.call("/apps/" + app["id"] + "/api-keys", {})
    key = issued["api_key"]
    print("fixture", app["id"], issued["key_id"])
    case = deepcopy(next(c for c in suite["cases"] if c["name"] == "service_area"))
    case["turns"][0].update(
        evidence=[chunk],
        memory={"a": "西区"},
        task=dict(subject="a", status="needs_input"),
        claim="fact",
    )
    positive = dict(version=2, cases=[case])
    example, _ = next(quality.dataset(positive))
    capture(folder, client, admin, key, example, "fixture-agent")
    _, report = ev.evaluate(folder, suite=positive)
    print("POSITIVE_CONTROL", json.dumps(report), flush=True)
    assert (
        not report["failures"]
        and report["metered_tokens"] == 11
        and report["reported_model_tokens"] == 6
    )


def main():
    suite = ev.read(ev.FIXTURES / "quality-dev.json")
    cases = list(quality.dataset(suite))
    with fixture["environment"]() as args:
        folder = args[0]
        provider = fixture["retrieval_provider"]
        with provider() as (endpoint, _), fixture["start"](
            *args,
            "lite",
            {"IRIS_MODEL_ALLOWED_ENDPOINTS": endpoint},
        ) as url:
            key = (folder / "iris-api-key").read_text().strip()
            print("fixture", folder.name, "app_bootstrap", key.split("_", 2)[1])
            admin = Client(url, args[-1])
            fixture["mock_agent"](admin)
            client = Client(url)
            positive_control(folder, client, admin, suite, endpoint)
            for case, _ in cases:
                capture(folder, client, admin, key, case)
            _, report = ev.evaluate(folder, suite=suite)
            print(
                "NEGATIVE_CONTROL",
                json.dumps({k: v for k, v in report.items() if k != "failures"}),
            )
            assert (
                report["metered_tokens"]
                == 2 * report["turns"]
                == report["unpriced_tokens"]
            )
            assert "task_success" not in report["scores"] and not report["reviewed"]
            for case, rules in cases:
                for n, rule in enumerate(rules, 1):
                    failures = report["failures"].get(f"{case['name']}/{n}", [])
                    for field, metric in [
                        ("actions", "tools"),
                        ("memory", "memory"),
                        ("task", "task_state"),
                        ("claim", "grounding"),
                        ("evidence", "retrieval"),
                    ]:
                        assert bool(rule.get(field)) == (metric in failures), (
                            case["name"],
                            n,
                            metric,
                        )
            sid = None
            ids = set()
            for i in range(100):
                step = dict(
                    sender_id="bob" if i % 2 else "alice", content=f"turn-{i+1:03}"
                )
                output, _ = invoke(client, key, sid, step)
                sid = output["session_id"]
                ids.add(output["run_id"])
            assert len(ids) == 100
            print(
                "PASS 100 sequential turns with alternating speakers and distinct replies"
            )
    assert not folder.exists()


if __name__ == "__main__":
    main()
