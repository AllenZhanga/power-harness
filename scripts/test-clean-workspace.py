"""Fresh install, tenant isolation and app grants, using disposable MySQL and Redis."""
import runpy
from pathlib import Path

fixture = runpy.run_path(str(Path(__file__).with_name("test_fixture.py")))
Client = fixture["Client"]


def empty(admin):
    configs = admin.call("/configs")["items"]
    assert [(c["kind"], c["config_key"]) for c in configs] == [("workspace", "default")]
    assert "default_model" not in configs[0]["published_document"]
    apps = admin.call("/apps")["items"]
    assert len(apps) == 1 and not apps[0].get("default_agent")
    assert not admin.call("/config-templates/agent")
    assert not admin.call("/config-templates/model")
    assert not admin.call("/config-templates/policy")["tool"]
    assert not admin.call("/config-templates/tool")["name"]
    assert not admin.call("/config-templates/skill")["instructions"]
    missing = admin.call("/config-previews/agent", dict(document={}), 422)
    assert missing["error"]["code"] == "MODEL_REQUIRED"


def check_inheritance(admin):
    workspace = next(c for c in admin.call("/configs")["items"] if c["kind"] == "workspace")
    path = "/configs/" + workspace["id"]
    initial = admin.call(path)["versions"][0]
    version = admin.call(
        path + "/versions",
        dict(version_key="2", document=dict(initial["document"], default_model="mock")),
    )
    print("workspace", workspace["id"], initial["id"], version["id"])
    versions = path + "/versions/"
    validation = admin.call(versions + version["id"] + "/validate", {})
    assert validation["valid"], validation
    admin.call(
        versions + version["id"] + "/publish",
        dict(expected_version=version["version"], validated_digest=validation["digest"]),
    )
    fixture["publish"](admin, "agent", "inherited", {})
    result = admin.call(
        versions + initial["id"] + "/publish",
        dict(expected_version=initial["version"]),
        422,
    )
    assert result["error"]["code"] == "MODEL_REQUIRED"
    assert admin.call(path)["published_version_id"] == version["id"]


def grants(admin):
    body = dict(name="Client", app_key="client", allowed_agents=[], scopes=["runs:read"])
    admin.call("/apps", dict(body, allowed_agents=["after-sales"]), 422)
    admin.call("/apps", dict(body, default_agent="missing", allowed_agents=["*"]), 422)
    admin.call(
        "/test-cases",
        dict(name="empty", fixture=dict(steps=[dict(content="hello")]), expected={}),
        400,
    )
    draft = admin.call("/configs", dict(kind="agent", config_key="draft", name="Draft"))
    print("draft", draft["id"])
    admin.call("/apps", dict(body, allowed_agents=["draft"]), 422)
    fixture["mock_agent"](admin)
    body.update(default_agent="mock-agent")
    denied = admin.call("/apps", body, 422)
    assert denied["error"]["code"] == "DEFAULT_AGENT_DENIED"
    body.update(allowed_agents=["mock-agent"])
    app = admin.call("/apps", body)
    print("app", app["id"])
    path = "/apps/" + app["id"]
    body.update(quota=app["quota"], expected_version=app["version"])
    admin.call(path, dict(body, allowed_agents=[]), 422, method="PATCH")
    admin.call(path, dict(body, allowed_agents=["missing"]), 422, method="PATCH")
    updated = admin.call(path, dict(body, allowed_agents=["*"]), method="PATCH")
    assert updated["default_agent"] == "mock-agent"
    return updated["id"]


with fixture["environment"]() as env:
    password = env[-1]
    with fixture["start"](*env, "lite") as url:
        root = Client(url, password)
        empty(root)
        root.call("/iam/tenants", {}, 403)
        app_id = grants(root)
        check_inheritance(root)
    with fixture["start"](*env, "lite") as url:
        root = Client(url, password)
        app = next(a for a in root.call("/apps")["items"] if a["id"] == app_id)
        assert app["default_agent"] == "mock-agent" and app["allowed_agents"] == ["*"]
        assert len(root.call("/configs")["items"]) == 5
        print("clean workspace, explicit grants and restart passed")
