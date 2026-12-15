#!/usr/bin/env python3
"""Exercise destructive operations only against the disposable identity test stack."""

from pathlib import Path
import runpy
import sys
import time
import uuid

sys.dont_write_bytecode = True
fixture = runpy.run_path(str(Path(__file__).with_name("test_fixture.py")))
Client = fixture["Client"]


def checks(url, password):
    root = Client(url, password)
    fixture["mock_agent"](root)
    call = root.call
    tag = uuid.uuid4().hex[:10]

    def delete(path, status=200):
        return call(path, method="DELETE", status=status)

    def config_path(item):
        return (
            f"/configs/{item['id']}?expected_version={item['version']}"
            f"&versions_token={item['versions_token']}"
        )

    def create(kind):
        item = call("/configs", dict(kind=kind, config_key=kind + tag, name=kind + tag))
        print(kind, item["id"])
        return item

    def publish(path, number):
        v = call(
            path,
            dict(
                version_key=str(number),
                document=dict(
                    provider="deepseek",
                    model_id="fixture",
                    base_url="https://api.deepseek.com",
                ),
                api_key="sk-fixture-" + tag,
            ),
        )
        print("version", v["id"])
        version = path + "/" + v["id"]
        validation = call(version + "/validate", {})
        assert validation["valid"], validation
        return call(
            version + "/publish",
            dict(expected_version=v["version"], validated_digest=validation["digest"]),
        )

    for kind in ("tool", "skill", "policy"):
        delete(config_path(create(kind)))
    model = create("model")
    path = "/configs/" + model["id"]
    first = publish(path + "/versions", 1)
    first_path = (
        path + "/versions/" + first["id"] + "?expected_version=" + str(first["version"])
    )
    delete(first_path, 409)
    publish(path + "/versions", 2)
    agent = create("agent")
    owner = "/configs/" + agent["id"]
    draft = call(
        owner + "/versions",
        dict(version_key="1", document=dict(model=model["config_key"] + "@1")),
    )
    print("draft", draft["id"])
    delete(config_path(agent), 409)
    delete(first_path, 409)
    delete(config_path(call(path)), 409)
    delete(
        owner
        + "/versions/"
        + draft["id"]
        + "?expected_version="
        + str(draft["version"])
    )
    delete(first_path)
    assert len(call(path)["versions"]) == 1
    delete(config_path(call(path)))
    delete(config_path(call(owner)))
    call(path, status=404)
    print("version locks, pinned dependency and credentials OK")

    app = call(
        "/apps",
        dict(
            app_key="app-" + tag,
            name="app-" + tag,
            allowed_agents=["mock-agent"],
            scopes=["runs:write"],
        ),
    )
    print("app", app["id"])
    path = "/apps/" + app["id"]
    delete(path + "?expected_version=" + str(app["version"]), 409)
    key = call(path + "/api-keys", {}, idem=tag)["key_id"]
    print("key id", key)
    delete("/api-keys/" + key, 409)
    call("/api-keys/" + key + "/revoke", {})
    delete("/api-keys/" + key)
    call(path + "/api-keys", {}, idem=tag, status=410)
    assert not call(path + "/api-keys")["items"]
    app = call(
        path,
        dict(app, status="inactive", expected_version=app["version"]),
        method="PATCH",
    )
    call(path + "/api-keys", {}, status=409)
    delete(path + "?expected_version=" + str(app["version"]))
    delete("/apps/app_bootstrap?expected_version=1", 409)
    print("app and key retirement OK")

    def wait(path):
        for _ in range(150):
            result = call(path)
            if result["status"] not in ("queued", "running"):
                return result
            time.sleep(0.2)
        raise AssertionError("timeout " + path)

    def session(sid):
        s = call("/sessions/" + sid)
        return dict(id=sid, version=s["version"])

    body = dict(agent="mock-agent", messages=[dict(content="hello", sender_id=tag)])
    run = call("/playground/runs", body, status=(200, 202), idem=tag)
    print("run", run["run_id"], run["session_id"])
    assert wait("/runs/" + run["run_id"])["status"] == "completed"
    one = session(run["session_id"])
    two = session(call("/sessions", dict(agent="mock-agent"))["session_id"])
    print("second", two)
    call(
        "/sessions/delete-selected",
        dict(sessions=[one, dict(two, version=-1)]),
        status=409,
    )
    assert session(one["id"]) == one
    replay = call("/runs/" + run["run_id"] + "/replays", {})
    print("replay", replay["id"])
    report_path = "/test-executions/" + replay["id"]
    wait(report_path)
    delete("/sessions/" + one["id"] + "?expected_version=" + str(one["version"]), 409)
    delete(report_path)
    assert session(one["id"]) == one
    call("/sessions/delete-selected", dict(sessions=[one, two]))
    for s in (one, two):
        call("/sessions/" + s["id"], status=404)
    call("/runs/" + run["run_id"], status=404)
    call("/playground/runs", body, idem=tag, status=410)
    print("batch conflict rollback and history OK")

    case = call(
        "/test-cases",
        dict(
            name=tag,
            fixture=dict(
                agent="mock-agent", steps=[dict(sender_id=tag, content="hello")]
            ),
            expected=dict(status="completed"),
        ),
    )
    execution = call("/test-executions", dict(test_case_ref=case["id"], mode="mock"))
    print("case, execution", case["id"], execution["id"])
    path = "/test-executions/" + execution["id"]
    case_path = (
        "/test-cases/" + case["id"] + "?expected_version=" + str(case["revision"])
    )
    delete(case_path, 409)
    result = wait(path)
    assert result["status"] == "completed", result["status"]
    trial = session(result["session_id"])
    print("test session", trial)
    delete(
        "/sessions/" + trial["id"] + "?expected_version=" + str(trial["version"]), 409
    )
    delete(path)
    call("/sessions/" + trial["id"], status=404)
    delete(case_path)
    print("test execution ownership OK")

    upload = call(
        "/media/uploads",
        dict(
            filename="fixture.txt", mime_type="text/plain", size_bytes=4, temporary=True
        ),
    )
    print("media", upload["resource_ref"])
    path = "/media/uploads/" + upload["upload_id"]
    call(
        path + "/content",
        b"test",
        method="PUT",
        extra={"Content-Type": "application/octet-stream"},
    )
    media = call(path + "/complete", {})
    delete("/media/" + media["id"] + "?expected_status=uploading", 409)
    sid = call("/sessions", dict(agent="mock-agent"))["session_id"]
    print("attachment session", sid)
    call(
        "/sessions/" + sid + "/messages",
        dict(messages=[dict(content=[dict(type="file", resource_ref=media["id"])])]),
    )
    delete("/media/" + media["id"] + "?expected_status=ready", 409)
    delete("/sessions/" + sid + "?expected_version=" + str(session(sid)["version"]))
    delete("/media/" + media["id"] + "?expected_status=ready")
    assert all(f["id"] != media["id"] for f in call("/media")["items"])
    print("media OK")

    # Personal chat and business calls can share the built-in app with the console.
    key = call("/apps/app_bootstrap/api-keys", {})
    print("business key id", key["key_id"])
    business = call("/runs", body, key=key["api_key"], status=(200, 202))
    personal = call("/me/chat", dict(agent="mock-agent", text=tag))
    for source in (business, personal):
        print("protected", source["run_id"], source["session_id"])
        wait("/runs/" + source["run_id"])
        protected = session(source["session_id"])
        delete(
            "/sessions/"
            + protected["id"]
            + "?expected_version="
            + str(protected["version"]),
            409,
        )
        call("/sessions/delete-selected", dict(sessions=[protected]), status=409)
        assert session(protected["id"]) == protected

    call("/iam/tenants", {}, 403)
    pwd = uuid.uuid4().hex + "A1!"
    member = call(
        "/iam/members",
        dict(
            username="observer-" + tag,
            display_name="observer",
            password=pwd,
            roles=["operator"],
            groups=[],
            attributes={},
        ),
    )
    print("member", member["id"])
    reader = Client(url, pwd, "default", "observer-" + tag)
    sid = call("/sessions", dict(agent="mock-agent"))["session_id"]
    print("console session", sid)
    path = "/sessions/" + sid + "?expected_version=1"
    reader.call(path, method="DELETE", status=403)
    call(path, method="DELETE")
    print("personal, API, and role protection OK")


if __name__ == "__main__":
    with fixture["environment"]() as env:
        with fixture["start"](*env, "lite") as url:
            checks(url, env[-1])
