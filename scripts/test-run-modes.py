"""Verify execution boundaries on disposable SaaS data. Run after packaging."""

import json
import runpy
import time
from pathlib import Path
from uuid import uuid4

fixtures = runpy.run_path(str(Path(__file__).with_name("test_fixture.py")))
Client = fixtures["Client"]
publish = fixtures["publish"]
messages = [dict(content="check")]


def function(call_id, name, **args):
    return dict(
        role="assistant",
        tool_calls=[
            dict(
                id=call_id,
                type="function",
                function=dict(name=name, arguments=json.dumps(args)),
            )
        ],
    )


def configure(client, executor, **extra):
    name = "check_" + executor
    publish(
        client,
        "tool",
        name,
        dict(
            name=name,
            description="fixture",
            execution_mode=executor,
            effect="read" if executor == "java" else "write",
            input_schema={"type": "object"},
            **extra
        ),
    )
    publish(
        client,
        "model",
        name + "-model",
        dict(
            provider="mock",
            script=[
                function("first", name),
                function(
                    "final", "respond", status="completed", reply="fixture completed"
                ),
            ],
        ),
    )
    publish(
        client,
        "agent",
        name + "-agent",
        dict(
            instructions="fixture",
            model=name + "-model",
            builtin_tools=["respond"],
            tools=[name],
        ),
    )
    return dict(agent=name + "-agent", messages=messages)


def wait(call, out, expected):
    path = "/runs/" + out["run_id"]
    for _ in range(100):
        run = call(path)
        if run["status"] not in ("running", "queued"):
            print(
                run["session_id"],
                run["id"],
                run["mode"],
                run["status"],
                [a["id"] for a in run["actions"]],
            )
            assert run["status"] == expected, (run["status"], run.get("error"))
            return run
        time.sleep(0.12)
    raise AssertionError(path)


def simulate(client, body, key):
    call = client.call
    idem = uuid4().hex
    out = call(
        "/playground/runs", dict(body, simulate_tools=True), (200, 202), idem=idem
    )
    run = wait(call, out, "needs_action")
    assert run["mode"] == "tool_simulation"
    call("/playground/runs", body, 409, idem=idem)
    path = "/runs/" + run["id"]
    action = run["actions"][0]
    assert action["execution_mode"] == "caller" and action["status"] == "requested"
    act = path + "/actions/" + action["id"]
    more = dict(session_id=run["session_id"], messages=messages)
    denied = 403 if client.session["environment"] == "default" else 404
    call(path, key=key, status=denied)
    call(act + "/claim", {}, denied, key=key)
    call("/runs", more, denied, key=key)
    call("/playground/runs", more, 409)
    if action["effect"] == "write" and body["agent"] == "check_caller-agent":
        # Same tool and arguments must still be usable in a normal session.
        other = wait(call, call("/playground/runs", body, (200, 202)), "needs_action")
        assert other["mode"] == "live"
        other_path = "/runs/" + other["id"]
        call(
            other_path + "/actions/" + other["actions"][0]["id"] + "/simulate",
            dict(status="succeeded"),
            403,
        )
        call(other_path + "/cancel", {}, (200, 202))
    if body["agent"] == "check_http-agent":
        call(act + "/simulate", dict(status="succeeded", output={}), 422)
        assert call(path)["actions"][0]["status"] == "requested"
    call(
        act + "/simulate",
        dict(status="succeeded", output={"checked": True}),
        (200, 202),
    )
    finished = wait(call, out, "completed")
    assert finished["actions"][0]["result"]["checked"] is True
    call("/playground/runs", more, 409)
    return run


def exercise(client, environment):
    assert client.session["environment"] == environment
    call = client.call
    app = (
        "app_bootstrap"
        if environment == "default"
        else call(
            "/apps",
            dict(
                name="integration",
                app_key="integration",
                allowed_agents=["*"],
                scopes=["runs:write", "runs:read", "tools:execute"],
            ),
        )["id"]
    )
    cred = call("/apps/" + app + "/api-keys", {})
    print(environment, app, cred["key_id"])
    key = cred["api_key"]
    caller = configure(client, "caller")
    for override in (dict(mode="sandbox"), dict(simulate_tools=True)):
        call("/runs", dict(caller, **override), 400, key=key)
    call("/playground/runs", dict(caller, simulate_tools="true"), 400)
    out = call("/runs", caller, (200, 202), key=key)
    run = wait(call, out, "needs_action")
    assert run["mode"] == "live"
    path = "/runs/" + run["id"]
    aid = run["actions"][0]["id"]
    action = path + "/actions/" + aid
    call(action + "/simulate", dict(status="succeeded"), 403)
    token = call(action + "/claim", {}, key=key)["execution_token"]
    call(
        path + "/tool-results",
        dict(
            results=[
                dict(
                    action_id=aid,
                    execution_token=token,
                    status="succeeded",
                    output={"actual": True},
                )
            ]
        ),
        (200, 202),
        key=key,
    )
    assert wait(call, out, "completed")["actions"][0]["result"]["actual"] is True
    call(
        "/playground/runs",
        dict(session_id=run["session_id"], messages=messages, simulate_tools=True),
        409 if environment == "default" else 403,
    )
    simulate(client, caller, key)
    java = configure(client, "java", handler="echo")
    for endpoint, auth in [("/runs", key), ("/playground/runs", None)]:
        real = wait(call, call(endpoint, java, (200, 202), key=auth), "completed")
        assert real["mode"] == "live" and real["actions"][0]["execution_mode"] == "java"
    simulated = simulate(client, java, key)
    if environment == "default":
        fork = call("/sessions/" + simulated["session_id"] + "/fork", {})
        print("fork", fork["session_id"])
        call(
            "/playground/runs",
            dict(session_id=fork["session_id"], messages=messages),
            409,
        )
        assert call("/sessions/" + fork["session_id"])["config_snapshot"][
            "_playground_simulation"
        ]
        assert any(
            row["id"] == simulated["session_id"] and row["simulated_tools"] == "true"
            for row in call("/sessions")["items"]
        )
        http = configure(
            client,
            "http",
            url="https://model.invalid/check",
            output_format="json",
            output_schema={"type": "object", "required": ["checked"]},
        )
        simulate(client, http, key)
        case = call(
            "/test-cases",
            dict(
                name="fixture",
                fixture=dict(agent=java["agent"], steps=messages),
                expected=dict(status="completed"),
            ),
        )
        execution = call(
            "/test-executions", dict(test_case_ref=case["id"], mode="mock")
        )
        print("case", case["id"], execution["id"])
        for _ in range(100):
            trial = call("/test-executions/" + execution["id"])
            if trial["status"] not in ("queued", "running"):
                break
            time.sleep(0.2)
        assert trial["status"] in ("completed", "passed"), trial.get("error")
        sid = trial["session_id"]
        result = call("/sessions/" + sid + "/runs")["items"][0]
        print(sid, result["id"])
        assert result["mode"] == "test"
        call("/runs/" + result["id"], key=key, status=403)
        call("/playground/runs", dict(session_id=sid, messages=messages), 409)
    return path


def main():
    with fixtures["environment"]() as args, fixtures["start"](
        *args, "lite", {"IRIS_TOOL_ALLOWED_HOSTS": "model.invalid"}
    ) as url:
        password = args[-1]
        root = Client(url, password)
        exercise(root, "default")
        root.call("/iam/tenants", {}, 403)


if __name__ == "__main__":
    main()
