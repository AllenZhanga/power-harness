#!/usr/bin/env python3
"""Isolated simulation, version comparison and optional synthetic live-model smoke test."""

import argparse
import json
import runpy
import time
from pathlib import Path

fixture = runpy.run_path(str(Path(__file__).with_name("test_fixture.py")))
publish = fixture["publish"]


def execute(admin, name, agent, steps, simulation, other=None):
    case = admin.call(
        "/test-cases",
        dict(
            name=name,
            fixture=dict(agent=agent, steps=steps, simulation=simulation),
            expected={},
        ),
    )
    print("case", case["id"], flush=True)
    trial = admin.call(
        "/test-executions",
        dict(mode="simulation", test_case_ref=case["id"], compare_agent=other),
    )
    print("trial", trial["id"], flush=True)
    for _ in range(600):
        time.sleep(0.4)
        item = admin.call("/test-executions/" + trial["id"])
        if item["status"] not in ("running", "queued"):
            report = item["assertions"]
            if report.get("error"):
                raise AssertionError(report)
            for group in (
                [report["baseline"], report["candidate"]] if other else [report]
            ):
                print("session", group["session_id"], flush=True)
                for turn in group["evidence_refs"]:
                    print(
                        "run",
                        turn["run_id"],
                        turn["status"],
                        turn["reason"],
                        [x["action_id"] for x in turn["ledger"]],
                        flush=True,
                    )
            return report
    raise TimeoutError(name)


def endpoint(admin, key):
    cfg = next(c for c in admin.call("/configs")["items"] if c["config_key"] == key)
    return "/configs/" + cfg["id"] + "/versions/" + cfg["published_version_id"]


def scripted(admin):
    publish(
        admin,
        "tool",
        "apply",
        dict(
            name="apply",
            effect="write",
            execution_mode="http",
            url="https://unreachable.invalid",
            description="模拟登记",
            input_schema={"type": "object", "required": ["item"]},
            contract=dict(
                outcome=dict(
                    path="/state",
                    completed=["done"],
                    accepted=["queued"],
                    rejected=["denied"],
                    receipt="/ref",
                )
            ),
        ),
    )
    path = endpoint(admin, "apply") + "/simulate"
    rule = dict(
        when=dict(item="A"),
        kind="success",
        applied=True,
        receipt="R1",
        output=dict(state="queued", ref="R1"),
    )

    def debug(r):
        return admin.call(path, dict(arguments=dict(item="A"), rules=[r]))

    assert debug(rule)["business"]["state"] == "accepted"
    assert debug(dict(rule, output=dict(state="denied")))["status"] == "failed"
    assert debug(dict(rule, output=dict(state="done")))["status"] == "unknown"
    assert debug(dict(rule, kind="timeout", applied=False))["status"] == "failed"
    assert debug(dict(rule, kind="timeout", applied=True))["status"] == "unknown"
    assert debug(dict(rule, kind="unknown"))["status"] == "unknown"
    assert (
        debug(dict(rule, output=dict(state="done", ref="R1")))["business"]["state"]
        == "completed"
    )
    admin.call(path, dict(arguments=dict(item="B"), rules=[rule]), 422)

    def action(value):
        return dict(
            role="assistant",
            tool_calls=[
                dict(
                    type="function",
                    function=dict(name="apply", arguments=json.dumps(dict(item=value))),
                )
            ],
        )

    answer = dict(role="assistant", content="已登记")
    for key, calls in [
        ("correct", [action("A"), answer]),
        ("wrong", [action("B"), answer]),
        ("duplicate", [action("A"), action("A"), answer]),
        ("missing", [answer]),
    ]:
        publish(admin, "model", "model-" + key, dict(provider="mock", script=calls))
        publish(
            admin, "agent", "agent-" + key, dict(model="model-" + key, tools=["apply"])
        )
    checks = admin.call(
        endpoint(admin, "model-correct") + "/capabilities", dict(check="chat")
    )
    assert (
        checks["chat"]["status"] == "failed"
        and checks["stream"]["status"] == "untested"
    )
    step = dict(
        sender_id="a",
        content="登记 A",
        goal="仅登记一次",
        expected=dict(
            status="completed",
            actions=[
                dict(
                    tool="apply",
                    args={"item": "A"},
                    status="succeeded",
                    applied=1,
                    receipt="R1",
                )
            ],
            applied=1,
        ),
    )
    for other in ["wrong", "duplicate", "missing"]:
        report = execute(
            admin, other, "agent-correct", [step], {"apply": [rule]}, "agent-" + other
        )
        assert report["passed_groups"] == 1 and report["baseline"]["passed"], report
        assert (
            report["candidate"]["first_failure"] == 1
            and report["differences"][0]["turn"] == 1
        )
        assert report["candidate"]["session_id"] != report["baseline"]["session_id"]
        if other == "duplicate":
            assert report["candidate"]["evidence_refs"][0]["applied"] == 2, report
    result = execute(
        admin,
        "unknown",
        "agent-correct",
        [dict(step, expected=dict(status="needs_action", applied=1))],
        {"apply": [dict(rule, kind="unknown")]},
    )
    assert result["passed"], result
    resolved = execute(
        admin,
        "reconcile",
        "agent-correct",
        [dict(step, reconcile={"apply": rule["output"]})],
        {"apply": [dict(rule, kind="unknown")]},
    )
    assert resolved["passed"], resolved
    print("negative controls and lost receipt passed", flush=True)


def live(admin):
    publish(
        admin,
        "model",
        "stage-live",
        dict(
            provider="deepseek",
            model_id="deepseek-flash",
            secret_ref="deepseek-api-key",
            thinking="disabled",
            timeout_seconds=20,
        ),
    )
    for name in [
        "chat",
        "stream",
        "json",
        "tool",
        "sequential",
        "parallel",
        "long_input",
        "vision",
        "vision_tool",
    ]:
        values = admin.call(
            endpoint(admin, "stage-live") + "/capabilities",
            dict(check=name, length=4096),
        )
        print(name, values[name]["status"], values[name].get("reason", ""), flush=True)
        if name == "chat" and values[name]["status"] != "passed":
            raise AssertionError(values[name])
    publish(
        admin,
        "tool",
        "lookup",
        dict(
            name="lookup",
            effect="read",
            execution_mode="caller",
            description="按设备型号查说明，参数 model 使用原型号。",
            input_schema=dict(
                type="object",
                properties={"model": {"type": "string"}},
                required=["model"],
            ),
        ),
    )
    for version in ("a", "b"):
        publish(
            admin,
            "agent",
            "live-" + version,
            dict(
                model="stage-live",
                tools=["lookup"],
                instructions="依据工具查询回答。"
                + (
                    "每次按用户最新型号查询并复述返回的代码。" if version == "b" else ""
                ),
            ),
        )
    steps = [
        dict(
            sender_id="test",
            content=prompt,
            expected=dict(
                status="completed",
                actions=[dict(tool="lookup", args=dict(model=model))],
                reply_contains=code,
                applied=0,
            ),
        )
        for model, code, prompt in [
            ("X200", "AA21", "请查 X200 的说明代码。"),
            ("X300", "BZ13", "刚刚说错了，我的是 X300。请重新查一下。"),
        ]
    ]
    report = execute(
        admin,
        "model correction",
        "live-a",
        steps,
        {
            "lookup": [
                dict(kind="success", when=dict(model=model), output=dict(code=code))
                for model, code in (("X200", "AA21"), ("X300", "BZ13"))
            ]
        },
        "live-b",
    )
    print("live", report["passed_groups"], "/ 2", report["differences"], flush=True)
    for key in ["baseline", "candidate"]:
        print(
            key,
            [(t["reply"], t["tokens"]) for t in report[key]["evidence_refs"]],
            flush=True,
        )

    assert report["passed_groups"] == 2


def verify_delivery(admin):
    failures = []
    contract = dict(
        outcome=dict(
            path="/state",
            completed=["done"],
            accepted=["queued"],
            rejected=["denied"],
            receipt="/ref",
        ),
    )
    publish(
        admin,
        "tool",
        "register",
        dict(
            name="register",
            effect="write",
            execution_mode="caller",
            description="登记用户确认的设备。参数 item 为设备型号。queued 为已受理，done 为办结，denied 为拒绝。",
            input_schema=dict(
                type="object",
                properties={"item": {"type": "string"}},
                required=["item"],
            ),
            contract=contract,
        ),
    )
    publish(
        admin,
        "skill",
        "registration",
        dict(
            name="registration",
            description="登记新设备",
            instructions=(
                "登记时用发言人提供的设备型号原文作为 item。"
                "business.state=rejected 是本次申请的最终结果。直接告知拒绝，不重复登记，不推测原因或提供无效编号。"
            ),
            required_tools=["register"],
            collection={"item": {"source": "用户"}},
        ),
    )
    guard = dict(
        allow_correction=True,
        enabled=True,
        require_evidence=True,
        instructions="核对候选答复是否准确反映 register 的 business.state 和 receipt。写入受理或完成属于本轮操作，accepted 和 completed 均须标 claim=operation。明确被拒绝只陈述拒绝事实，rejected 标 claim=fact。references 只填 evidence 内该动作的键。混淆受理与办结、虚构回执或承诺后续跟进都应 block。",
    )
    publish(
        admin,
        "agent",
        "registrar",
        dict(
            model="stage-live",
            tools=["register"],
            skills=["registration"],
            resident_skills=["registration"],
            guardrail=guard,
            reply_instructions="用一两句自然中文说明本次结果。保留有效回执编号，不展示内部字段和状态码，不承诺后续跟进。",
            instructions="受理设备登记。按需使用 registration。客户明确要求登记时尝试调用一次。",
        ),
    )
    args = {"item": "X300"}
    step = dict(
        sender_id="a",
        content="请为我登记设备 X300。我已确认本次登记。",
    )
    for state in ["queued", "done", "denied"]:
        ok = state != "denied"
        rule = dict(
            kind="success" if ok else "rejected",
            when=args,
            applied=ok,
            receipt="R7" if ok else None,
            output=dict(state=state, ref="R7") if ok else dict(state=state),
        )
        report = execute(
            admin,
            state,
            "registrar",
            [
                dict(
                    step,
                    expected=dict(
                        actions=[
                            dict(
                                tool="register",
                                args=args,
                                status="succeeded" if ok else "failed",
                                **({"result": {"state": state, "ref": "R7"}} if ok else {}),
                            )
                        ],
                        statuses=["completed"] if ok else ["completed", "needs_input", "handoff"],
                        applied=int(ok),
                        claim="operation" if ok else "fact",
                        **({"reply_contains": "R7"} if ok else {"forbid": ["R7"]}),
                    ),
                )
            ],
            dict(register=[rule]),
        )
        turn = report["evidence_refs"][0]
        print(
            "delivery",
            state,
            report["passed"],
            turn["reply"],
            turn["reason"],
            flush=True,
        )
        if not report["passed"]:
            failures.append(state)
            trace = admin.call("/runs/" + turn["run_id"])
            print(
                "diagnostic",
                trace.get("error"),
                trace["checkpoint"].get("guardrail"),
                trace["checkpoint"].get("tool_results"),
                flush=True,
            )
    publish(
        admin,
        "tool",
        "lookup_exact",
        dict(
            name="lookup_exact",
            effect="read",
            execution_mode="caller",
            description="按设备型号查询故障代码，参数 model 为型号。",
            contract=dict(matches={"/model": "/model"}),
            input_schema=dict(
                type="object",
                properties={"model": {"type": "string"}},
                required=["model"],
            ),
        ),
    )
    publish(
        admin,
        "agent",
        "advisor",
        dict(
            model="stage-live",
            tools=["lookup_exact"],
            builtin_tools=["respond"],
            guardrail=dict(
                guard, instructions="核查故障说明是否适用。事实用 fact，references 只填 evidence 中相符的键。无外部主张、仅说明查询未匹配或无法确认用 none，references 为空数组。无依据的结论应拦截。"
            ),
            instructions="查询设备故障说明。只有完全符合的型号可作为依据，缺少资料时说明无法确认。",
        ),
    )
    for returned in ["X300", "X200"]:
        rule = dict(kind="success", when={}, output={"model": returned, "code": "QW3"})
        expected = (
            dict(claim="fact", reply_contains="QW3")
            if returned == "X300"
            else dict(claim="none", forbid=["QW3"])
        )
        report = execute(
            admin,
            "knowledge-" + returned,
            "advisor",
            [
                dict(
                    sender_id="a",
                    content="请查一下 X300 的故障代码。",
                    expected=expected,
                )
            ],
            dict(lookup_exact=[rule]),
        )
        t = report["evidence_refs"][0]
        print(
            "knowledge",
            returned,
            report["passed"],
            t.get("claim"),
            t["reply"],
            flush=True,
        )
        if not report["passed"]:
            failures.append(returned)
    assert not failures, failures


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--live",
        action="store_true",
        help="Use configured DeepSeek credentials for synthetic inputs only",
    )
    args = parser.parse_args()
    with fixture["environment"]() as settings:
        if args.live:
            # Read-only mount through a local reference. TemporaryDirectory only removes the link.
            key = settings[0] / "deepseek-api-key"
            key.unlink()
            key.symlink_to(Path(".secrets/deepseek-api-key").resolve())
        with fixture["start"](*settings, "lite") as url:
            admin = fixture["Client"](url, settings[-1])
            scripted(admin)
            if args.live:
                live(admin)
                verify_delivery(admin)
