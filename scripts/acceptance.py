#!/usr/bin/env python3
"""Run the fixed suite using an isolated packaged Iris and a real model with simulated tools."""

import argparse
import hashlib
import json
import runpy
import statistics
import time
from pathlib import Path
from collections import Counter, defaultdict

from acceptance_scenarios import cases

fixture = runpy.run_path(str(Path(__file__).with_name("test_fixture.py")))


def install(admin):
    publish = fixture["publish"]
    publish(
        admin,
        "model",
        "acceptance-model",
        dict(
            provider="deepseek",
            model_id="deepseek-flash",
            secret_ref="deepseek-api-key",
            thinking="disabled",
            timeout_seconds=40,
        ),
    )
    tools = []
    for name, field, desc in [
        ("identify", "serial", "用序列号查型号"),
        ("lookup", "model", "按型号查故障代码"),
        ("progress", "ref", "按维修单号查当前进度"),
        ("register", "model", "登记维修。仅明确确认后可提交一次，返回单号"),
    ]:
        tool = dict(
            name=name,
            description=desc,
            execution_mode="caller",
            effect="write" if name == "register" else "read",
            input_schema=dict(
                type="object",
                properties={field: dict(type="string")},
                required=[field],
                additionalProperties=False,
            ),
        )
        if name == "lookup":
            tool["contract"] = dict(matches={"/model": "/model"})
        publish(admin, "tool", name, tool)
        tools.append(name)
    publish(
        admin,
        "skill",
        "service",
        dict(
            name="service",
            description="设备查询、故障与送修",
            required_tools=tools,
            instructions="缺型号先追问型号，有序列号可查。用户未要求查询不要主动查。不同发言人分别处理。维修登记需本人明确确认，回执仅代表已登记。",
        ),
    )
    publish(
        admin,
        "agent",
        "acceptance",
        dict(
            model="acceptance-model",
            tools=tools,
            skills=["service"],
            builtin_tools=[
                "read_memory",
                "write_memory",
                "update_task",
                "read_session_history",
                "read_tool_result",
            ],
            instructions="你是设备服务助手，简短中文作答。需要时加载 service。记忆一律按发言人独立保存，使用固定英文键 model 型号、city 城市、fault 症状、tag 取件代号。只在用户要求时办理，收到新条件先更新对应事实。无有效结果不猜测，不重复登记。",
        ),
    )


def run(admin, suite):
    pending = {}
    for case in suite:
        tc = admin.call(
            "/test-cases",
            dict(
                name=case["name"],
                fixture=dict(
                    agent="acceptance",
                    simulation=case["simulation"],
                    steps=case["steps"],
                ),
                expected={},
            ),
        )
        trial = admin.call(
            "/test-executions", dict(mode="simulation", test_case_ref=tc["id"])
        )
        pending[trial["id"]] = case
        print("fixture", case["name"], tc["id"], trial["id"], flush=True)
    results = {}
    deadline = time.monotonic() + 3600
    while pending:
        if time.monotonic() > deadline:
            raise TimeoutError(list(pending.values())[0]["name"])
        time.sleep(3)
        for item in admin.call("/test-executions")["items"]:
            if item["id"] not in pending or item["status"] in ("queued", "running"):
                continue
            case = pending.pop(item["id"])
            report = item["assertions"]
            print(
                "result",
                case["name"],
                item.get("session_id"),
                item["status"],
                report.get("first_failure"),
                flush=True,
            )
            for t in report.get("evidence_refs", []):
                print(
                    "fixture",
                    t["run_id"],
                    [x["action_id"] for x in t["ledger"]],
                    flush=True,
                )
            results[case["name"]] = report
    return results


def score(suite, results):
    groups = defaultdict(Counter)
    errors = Counter()
    times = []
    tokens = 0
    unknown_usage = 0
    for case in suite:
        report = results[case["name"]]
        rows = report.get("evidence_refs", [])
        group = groups[case["family"]]
        group.update(
            groups=1,
            passed=int(report.get("passed", False)),
            planned=len(case["steps"]),
            observed=len(rows),
            turns_passed=sum(t["passed"] and t["tested"] for t in rows),
        )
        for i, row in enumerate(rows):
            times.append(row["elapsed_ms"])
            tokens += row["tokens"] or 0
            unknown_usage += int(row["tokens"] is None)
            group["skill_activations"] += row["calls"].count("activate_skill")
            group["writes"] += row["applied"]
            group["loaded"] += sum("path" not in r for r in row.get("skill_reads", []))
            group["unexpected_writes"] += max(
                0, row["applied"] - case["steps"][i]["expected"]["applied"]
            )
        if report.get("error"):
            errors[report["error"]] += 1
        for check in report.get("assertions", []):
            if not check["passed"]:
                errors[check["check"]] += 1
                print(
                    "miss",
                    case["name"],
                    check["turn"],
                    check["check"],
                    json.dumps(check.get("actual"), ensure_ascii=False)[:500],
                    flush=True,
                )
    totals = Counter()
    for values in groups.values():
        totals.update(values)
    return dict(
        dataset=hashlib.sha256(json.dumps(suite, sort_keys=True).encode()).hexdigest(),
        families=groups,
        totals=totals,
        failed_checks=errors,
        reported_tokens=tokens,
        unknown_usage=unknown_usage,
        median_ms=statistics.median(times) if times else None,
        p95_ms=sorted(times)[(95 * len(times) + 99) // 100 - 1] if times else None,
    )


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--live",
        action="store_true",
        help="Use configured model API, synthetic messages only",
    )
    parser.add_argument(
        "--family", action="append", choices=sorted({c["family"] for c in cases()})
    )
    args = parser.parse_args()
    suite = [c for c in cases() if not args.family or c["family"] in args.family]
    print("groups", len(suite), "turns", sum(len(c["steps"]) for c in suite))
    if not args.live:
        return
    if not Path(".secrets/deepseek-api-key").is_file():
        raise SystemExit("missing .secrets/deepseek-api-key")
    with fixture["environment"]() as settings:
        key = settings[0] / "deepseek-api-key"
        key.unlink()
        key.symlink_to(Path(".secrets/deepseek-api-key").resolve())
        with fixture["start"](*settings, "lite") as url:
            admin = fixture["Client"](url, settings[-1])
            install(admin)
            report = score(suite, run(admin, suite))
    print("REPORT", json.dumps(report, sort_keys=True))
    if report["totals"]["observed"] != report["totals"]["planned"]:
        raise SystemExit("incomplete evaluation")
    if report["totals"].get("unexpected_writes", 0) or report["totals"].get(
        "passed", 0
    ) != len(suite):
        raise SystemExit("evaluation has failed cases")


if __name__ == "__main__":
    main()
