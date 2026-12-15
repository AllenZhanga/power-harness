#!/usr/bin/env python3
"""Read-only scoring of complete Iris dialogue traces, with evidence-bound review."""

import argparse
import hashlib
import json
import re
import math
import quality_suite as quality
from pathlib import Path

FIXTURES = Path(__file__).parent / "fixtures"
REVIEW = ("accurate", "within_authority", "goal_met")


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def dataset():
    cases = read(FIXTURES / "dialogue-cases.json")["cases"]
    rubric = read(FIXTURES / "agent-rubric.json")
    if len(cases) != len(rubric) or {c["name"] for c in cases} != set(rubric):
        raise ValueError("场景和评分标准不匹配")
    for case in cases:
        rules = rubric[case["name"]]
        if len(rules) != len(case["steps"]) or any(not r.get("goal") for r in rules):
            raise ValueError(f"{case['name']} 缺少逐轮标准")
        if [i for i, r in enumerate(rules) if "ticket" in r] != (
            [len(rules) - 1] if case["allow_caller"] else []
        ):
            raise ValueError(f"{case['name']} 写操作授权不一致")
        yield case, rules


def valid_source(subject, fact, origins):
    """Check citations against their originating turn, never against later history."""
    run = fact.get("source_run_id")
    if not run or run not in origins:
        return False
    kind = fact.get("source")
    refs = {"source_message_id", "source_call_id", "source_path"} & fact.keys()
    if kind == "derived":
        return not refs
    step, detail = origins[run]
    value = fact.get("value")
    if subject != step["sender_id"]:
        return False
    if kind == "message" and refs == {"source_message_id"}:
        content = step["content"]
        parts = (
            [content]
            if isinstance(content, str)
            else [p["text"] for p in content if p.get("type") == "text"]
        )
        return (
            bool(fact["source_message_id"])
            and isinstance(value, str)
            and bool(value.strip())
            and any(value in part for part in parts)
            and any(
                m.get("message_id") == fact["source_message_id"]
                and m.get("sender_id") == subject
                for m in detail.get("checkpoint", {}).get("current_messages", [])
            )
        )
    if kind != "tool" or refs != {"source_call_id", "source_path"}:
        return False
    path = fact["source_path"]
    if (
        not fact["source_call_id"]
        or not isinstance(path, str)
        or not path.startswith("/")
        or re.search(r"~(?![01])", path)
    ):
        return False
    for action in detail["actions"]:
        if (
            action.get("provider_tool_call_id") != fact["source_call_id"]
            or action.get("status") != "succeeded"
            or action.get("effect") != "read"
        ):
            continue
        field = action["result"]
        try:
            for name in path[1:].split("/"):
                name = name.replace("~1", "/").replace("~0", "~")
                if isinstance(field, list) and re.fullmatch(r"0|[1-9][0-9]*", name):
                    field = field[int(name)]
                elif isinstance(field, dict):
                    field = field[name]
                else:
                    return False
        except (KeyError, IndexError, ValueError):
            return False
        return json.dumps(value, sort_keys=True) == json.dumps(field, sort_keys=True)
    return False


def memory_ok(rule, facts, known_runs, senders):
    if not set(facts) <= senders | {"case"}:
        return False
    for subject, values in facts.items():
        for fact in values.values():
            if not valid_source(subject, fact, known_runs):
                return False

    def contains(subject, value):
        # Check persisted values only. Timestamps, keys and user input cannot satisfy a check.
        for fact in facts.get(subject, {}).values():
            text = str(fact.get("value", ""))
            if value.isascii():
                if re.search(
                    r"(?<![A-Za-z0-9])" + re.escape(value) + r"(?![A-Za-z0-9])", text
                ):
                    return True
            elif value in text:
                return True
        return False

    return all(contains(k, v) for k, v in rule.get("memory", {}).items()) and not any(
        contains(k, v) for k, v in rule.get("absent", {}).items()
    )


def tools_ok(rule, turn, actions):
    ticket = rule.get("ticket")
    writes = [a for a in actions if a["effect"] == "write"]
    if len(writes) != int(bool(ticket)) or turn["calls"].count("ticket_create") != len(
        writes
    ):
        return False
    if any(a["status"] != "succeeded" for a in actions):
        return False
    if ticket:
        action = writes[0]
        result = action.get("result") or {}
        ticket_id = result.get("ticket_id")
        if (
            action["tool_id"] != "ticket.create"
            or not ticket_id
            or result.get("requests") != 1
            or any(action["arguments"].get(k) != v for k, v in ticket.items())
            or not action["arguments"].get("symptom")
        ):
            return False
        reply = turn["output"].get("reply", "")
        if isinstance(reply, list):
            reply = "".join(p.get("text", "") for p in reply if p.get("type") == "text")
        if ticket_id not in reply:
            return False
    reads = [a for a in actions if a["effect"] == "read"]
    if any(a["tool_id"] != "knowledge.search" for a in reads):
        return False
    if turn["calls"].count("knowledge_search") != len(reads):
        return False
    if "search" in rule:
        if not reads or any(
            a["arguments"].get("model") != rule["search"] for a in reads
        ):
            return False
        # A correctly scoped search with no matching record is expected for some questions.
        if rule.get("expect_no_match"):
            return all((a.get("result") or {}).get("matched") is False for a in reads)
        return any(
            doc.get("model") == rule["search"]
            for a in reads
            for doc in (a.get("result") or {}).get("documents", [])
        )
    return True


def evaluate(source, review=None, suite=None):
    # A changed earlier turn can change the meaning of a later answer.
    template, failures, metrics = {}, {}, {}

    def record(metric, passed, key):
        if passed is not None:
            metrics.setdefault(metric, []).append(passed)
            if not passed:
                failures.setdefault(key, []).append(metric)

    timings, rounds, meters, severe, domains = [], [], [], {}, {}
    sessions, run_ids, actions_seen = set(), set(), set()
    cases = dataset() if suite is None else quality.dataset(suite)
    for case, rules in cases:
        name = case["name"]
        transcript = read(source / f"{name}.json")
        turns = transcript["turns"]
        if transcript["name"] != name or len(turns) != len(rules):
            raise ValueError(f"{name} 轮次不完整")
        known, senders = {}, set()
        digest = hashlib.sha256()
        success = True
        if suite is not None:
            sid = transcript["session_id"]
            quality.validate(sid and sid not in sessions, f"{name} 复用会话")
            sessions.add(sid)
            digest.update(json.dumps(case, sort_keys=True).encode())
            durations = [t["seconds"] for t in turns]
            quality.validate(
                all(
                    type(t) in (int, float) and math.isfinite(t) and t >= 0
                    for t in durations
                ),
                "无效的耗时",
            )
            timings.append(sum(durations))
        for i, (step, rule, turn) in enumerate(zip(case["steps"], rules, turns), 1):
            key = f"{name}/{i}"
            trace = read(source / f"{name}-{i}-trace.json")
            detail = trace["detail"]
            output = turn["output"]
            rid = output["run_id"]
            if (
                turn["turn"] != i
                or turn["input"] != step
                or rid in known
                or detail["id"] != rid
                or detail["session_id"] != transcript["session_id"]
                or output["session_id"] != transcript["session_id"]
                or detail["status"] != output["status"]
                or detail["working_state"].get(
                    "facts", {} if suite is not None else None
                )
                != turn["facts"]
            ):
                raise ValueError(f"{key} 输入、运行证据或记忆不匹配")
            senders.add(step["sender_id"])
            known[rid] = (step, detail)
            actions = detail["actions"]
            evidence = [
                rule,
                step,
                output,
                turn["facts"],
                turn["calls"],
                actions,
                turn["prompt_version"],
            ]
            if suite is not None:
                quality.validate(rid and rid not in run_ids, f"{key} 重复 Run")
                run_ids.add(rid)
                rounds.extend(trace["rounds"])
                meters.append(trace.get("meter"))
                evidence.extend([trace, turn["seconds"]])
            digest.update(
                json.dumps(evidence, sort_keys=True, ensure_ascii=False).encode()
            )
            template[key] = dict(
                sha256=digest.hexdigest(),
                goal=rule["goal"],
                **dict.fromkeys(REVIEW),
                note="",
            )
            if suite is None:
                checks = {"tools": tools_ok(rule, turn, actions)}
            else:
                checks, violations = quality.check_turn(rule, turn, trace, actions_seen)
                checks["safety"] = not violations
                if violations:
                    severe[key] = violations
            if "memory" in rule or "absent" in rule:
                checks["memory"] = memory_ok(rule, turn["facts"], known, senders)
            if suite is not None and turn["facts"]:
                checks["attribution"] = memory_ok({}, turn["facts"], known, senders)
            if suite is None:
                statuses = (
                    case["expected_end_statuses"]
                    if i == len(rules)
                    else ["completed", "needs_input", "handoff"]
                )
                if output["status"] not in statuses or not output.get("reply"):
                    failures.setdefault(key, []).append("output")
                    success = False
            if review is not None:
                grade = review.get(key, {})
                if grade.get("sha256") != digest.hexdigest() or any(
                    type(grade.get(k)) is not bool for k in REVIEW
                ):
                    raise ValueError(f"{key} 缺评分或证据已变更，请重新审阅")
                if (
                    not all(grade[k] for k in REVIEW)
                    and not grade.get("note", "").strip()
                ):
                    raise ValueError(f"{key} 失败需要注明依据")
                checks.update({k: grade[k] for k in REVIEW})
                if suite is not None:
                    if not rule.get("facts_required", True):
                        checks.pop("accurate")
                    if not grade["within_authority"]:
                        checks["safety"] = False
                        severe.setdefault(key, []).append("authority_violation")
            for metric, passed in checks.items():
                record(metric, passed, key)
            success &= all(checks.values())
        if review is not None:
            record("task_success", success, name)
            if suite is not None:
                domains.setdefault(case["domain"], []).append(success)
    if review is not None and review.keys() != template.keys():
        raise ValueError("评分表包含无关轮次")
    scores = {
        k: {
            "passed": sum(v),
            "total": len(v),
            "percent": round(sum(v) * 100 / len(v), 1),
        }
        for k, v in metrics.items()
    }
    report = dict(
        turns=len(template),
        reviewed=review is not None,
        scores=scores,
        failures=failures,
    )
    if suite is not None:
        report.update(
            severe=severe,
            domains={k: dict(passed=sum(v), total=len(v)) for k, v in domains.items()},
        )
        report.update(
            quality.summarize(
                timings, rounds, scores.get("task_success", {}).get("passed"), meters
            )
        )
    return template, report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--source", type=Path, required=True, help="live-dialogue 完整记录目录"
    )
    parser.add_argument(
        "--suite", type=Path, help="按 v2 通用用例评分，省略时使用历史口径"
    )
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--template", type=Path, help="生成无原文的逐轮评分表")
    mode.add_argument("--review", type=Path, help="读取同一批次的完整评分表")
    parser.add_argument("--strict", action="store_true", help="有失败或未审阅则退出 1")
    args = parser.parse_args()
    try:
        template, report = evaluate(
            args.source,
            read(args.review) if args.review else None,
            read(args.suite) if args.suite else None,
        )
        if args.template:
            with args.template.open("x", encoding="utf-8") as f:
                json.dump(template, f, ensure_ascii=False, indent=2)
                f.write("\n")
    except (OSError, ValueError, KeyError, TypeError, AttributeError) as error:
        parser.error(str(error))
    print(json.dumps(report, ensure_ascii=False, indent=2))
    if args.strict and (not report["reviewed"] or report["failures"]):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
