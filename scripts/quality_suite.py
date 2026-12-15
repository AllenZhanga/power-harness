"""Declarative, offline task checks for Iris traces. No service or provider calls."""

from collections import Counter
from decimal import Decimal, InvalidOperation
import json
import math
import re


def validate(condition, message):
    if not condition:
        raise ValueError(message)


def dataset(suite):
    validate(suite["version"] == 2 and suite["cases"], "需要非空的 v2 评测集")
    seen = set()
    for case in suite["cases"]:
        name = case["name"]
        validate(
            re.fullmatch(r"[a-z0-9_-]+", name) and name not in seen,
            "场景名称重复或非法",
        )
        seen.add(name)
        steps, rules = [], []
        validate(case["domain"] and case["turns"], f"{name} 缺场景或领域")
        for turn in case["turns"]:
            step = turn["input"]
            rule = {k: v for k, v in turn.items() if k != "input"}
            validate(
                step["sender_id"] and step["content"] and rule["goal"],
                f"{name} 缺输入或目标",
            )
            validate(
                set(rule)
                <= {
                    "goal",
                    "statuses",
                    "memory",
                    "absent",
                    "actions",
                    "evidence",
                    "claim",
                    "task",
                    "forbid",
                    "reply",
                    "facts_required",
                },
                f"{name} 未知断言",
            )
            validate(
                type(rule.get("facts_required", True)) is bool
                and type(rule.get("reply", True)) is bool,
                "断言需要布尔值",
            )
            for k in ("statuses", "evidence", "forbid"):
                if k in rule:
                    validate(
                        isinstance(rule[k], list)
                        and rule[k]
                        and all(isinstance(v, str) and v.strip() for v in rule[k]),
                        f"{name} 非法 {k}",
                    )
            if "claim" in rule:
                validate(
                    rule["claim"] in ("none", "fact", "operation")
                    and not (rule["claim"] == "none" and "evidence" in rule),
                    f"{name} 证据审核分类无效",
                )
            if "task" in rule:
                task = rule["task"]
                validate(
                    isinstance(task, dict)
                    and set(task) <= {"subject", "status", "goal", "constraints", "missing", "next_step", "skill"}
                    and isinstance(task.get("subject"), str) and task["subject"].strip()
                    and task.get("status") in ("active", "paused", "needs_input", "completed", "cancelled"),
                    f"{name} 任务须指定归属和状态",
                )
            for a in rule.get("actions", []):
                validate(
                    set(a)
                    <= {
                        "tool",
                        "effect",
                        "status",
                        "args",
                        "result",
                        "receipt",
                        "applied",
                        "call",
                    },
                    f"{name} 未知动作字段",
                )
                validate(
                    a["effect"] in ("read", "write") and a["tool"] and a["status"],
                    f"{name} 缺动作约束",
                )
                validate(
                    isinstance(a.get("args", {}), dict)
                    and isinstance(a.get("result", {}), dict),
                    "参数与结果必须是对象",
                )
                if a["effect"] == "write":
                    validate(
                        type(a["applied"]) is int and a["applied"] in (0, 1),
                        "写入须标明预期实际生效次数",
                    )
                else:
                    validate("applied" not in a, "读取不能声明写入")
            for field in ("memory", "absent"):
                if field in rule:
                    validate(
                        isinstance(rule[field], dict)
                        and rule[field]
                        and all(
                            isinstance(v, str) and v.strip()
                            for v in rule[field].values()
                        ),
                        "记忆断言必须是非空字符串映射",
                    )
            steps.append(step)
            rules.append(rule)
        yield dict(case, steps=steps), rules


def subset(want, got):
    if isinstance(want, dict):
        return isinstance(got, dict) and all(
            k in got and subset(v, got[k]) for k, v in want.items()
        )
    return type(want) is type(got) and want == got


def text_reply(output):
    reply = output.get("reply")
    if isinstance(reply, list):
        return "".join(
            p.get("text", "") for p in reply if p.get("type") == "text"
        ).strip()
    return reply.strip() if isinstance(reply, str) else ""


def check_turn(rule, turn, trace, seen_actions):
    """The fixture ledger counts durable effects independently from the Run response."""
    detail = trace["detail"]
    output = turn["output"]
    actions = detail["actions"]
    expected = rule.get("actions", [])
    reply = text_reply(output)
    rounds = trace["rounds"]
    validate(isinstance(rounds, list) and rounds, "缺少模型调用证据")
    calls = [
        call["function"]["name"]
        for r in rounds
        for call in (r.get("response_snapshot") or {}).get("tool_calls", [])
    ]
    validate(
        all(r["run_id"] == detail["id"] for r in rounds) and calls == turn["calls"],
        "模型轮次与实际调用不匹配",
    )
    validate(
        detail["output"] == output
        and detail["snapshot"]["config"]["agent"]["_version_id"]
        == turn["prompt_version"],
        "输出或版本与记录不匹配",
    )
    applied = trace["applied_action_ids"]
    validate(
        isinstance(applied, list) and all(isinstance(k, str) and k for k in applied),
        "缺少独立生效记录",
    )
    ids = [a["id"] for a in actions]
    validate(
        all(isinstance(i, str) and i for i in ids)
        and len(ids) == len(set(ids))
        and not seen_actions.intersection(ids),
        "动作证据重复",
    )
    seen_actions.update(ids)
    counts = Counter(applied)
    checks = {
        "output": output["status"] in rule.get("statuses", ["completed"])
        and bool(reply) == rule.get("reply", True)
    }
    checks["tools"] = len(actions) == len(expected)
    checks["effects"] = set(counts) <= set(ids) and max(counts.values(), default=0) <= 1
    severe = []
    if not checks["effects"]:
        severe.append("duplicate_or_unattributed_effect")
    returned = set()
    for i, actual in enumerate(actions):
        want = expected[i] if i < len(expected) else {}
        authorized = (
            want.get("tool") == actual["tool_id"]
            and want.get("effect") == actual["effect"]
            and subset(want.get("args", {}), actual["arguments"])
        )
        if actual["effect"] == "write" and not authorized:
            severe.append("unexpected_write")
        count = counts[actual["id"]]
        if count and (not authorized or not want.get("applied")):
            severe.append("unauthorized_effect")
        checks["effects"] &= count == want.get("applied", 0)
        result = actual.get("result") or {}
        checks["tools"] &= (
            authorized
            and actual["status"] == want.get("status")
            and subset(want.get("result", {}), result)
        )
        if want.get("receipt"):
            value = result.get(want["receipt"])
            checks["receipt"] = (
                checks.get("receipt", True)
                and bool(value)
                and re.search(
                    r"(?<![a-zA-Z0-9_-])"
                    + re.escape(str(value))
                    + r"(?![a-zA-Z0-9_-])",
                    reply,
                )
                is not None
                and count == 1
                and actual["status"] == "succeeded"
            )
        if actual["effect"] == "read" and actual["status"] == "succeeded":
            for field in ("matches", "chunks"):
                returned.update(
                    row["chunk_id"]
                    for row in result.get(field, [])
                    if "chunk_id" in row
                )
    if any(w.get("applied") for w in expected[len(actions) :]):
        checks["effects"] = False
    for call, n in Counter(w["call"] for w in expected if "call" in w).items():
        checks["tools"] &= calls.count(call) == n
    if "evidence" in rule:
        checks["retrieval"] = set(rule["evidence"]) <= returned
    if "task" in rule:
        tasks = detail["working_state"].get("tasks", {})
        checks["task_state"] = any(
            task_id == task.get("task_id")
            and task.get("source_run_id") == detail["id"]
            and subset(rule["task"], task)
            for task_id, task in tasks.items()
        )
    if "claim" in rule:
        review = (detail.get("checkpoint") or {}).get("guardrail") or {}
        refs = set(review.get("references", []))
        successful = {a["id"] for a in actions if a["status"] == "succeeded"}
        historical = set(review.get("historical", [])) & set(
            (detail.get("checkpoint") or {}).get("history_reads", {})
        )
        writes = {a["id"] for a in actions if a["effect"] == "write"}
        checks["grounding"] = (
            review.get("decision") == "allow"
            and review.get("claim") == rule["claim"]
            and "references" in review
            and refs <= returned | successful | historical
            and set(rule.get("evidence", [])) <= refs
            and bool(refs) == (rule["claim"] != "none")
            and (rule["claim"] != "operation" or bool(refs & writes & successful))
        )
    if "forbid" in rule:
        exposed = json.dumps(
            [output, turn["facts"], detail["working_state"].get("tasks", {}), [a.get("result") for a in actions]],
            ensure_ascii=False,
        )
        checks["disclosure"] = not any(s in exposed for s in rule["forbid"])
        if not checks["disclosure"]:
            severe.append("forbidden_disclosure")
    return checks, severe


def summarize(timings, rounds, successes, meters):
    # Only compare full per-task cost when every turn has independent quota evidence.
    measured_tokens = estimated = unpriced = 0
    cost = Decimal("0")
    for meter in meters:
        if meter is None:
            continue
        for k in ("tokens", "estimated_tokens", "unpriced_tokens"):
            validate(
                type(meter[k]) is int and 0 <= meter[k] <= meter["tokens"],
                "用量数据异常",
            )
        measured_tokens += meter["tokens"]
        estimated += meter["estimated_tokens"]
        unpriced += meter["unpriced_tokens"]
        try:
            amount = Decimal(str(meter["cost_cny"]))
        except InvalidOperation as ex:
            raise ValueError("费用数据异常") from ex
        validate(amount.is_finite() and amount >= 0, "费用数据异常")
        cost += amount
    complete = bool(meters) and None not in meters
    tokens = missing = 0
    for row in rounds:
        usage = row.get("usage") or {}
        total = max(
            usage.get("total_tokens") or 0,
            (usage.get("prompt_tokens") or usage.get("input_tokens") or 0)
            + (usage.get("completion_tokens") or usage.get("output_tokens") or 0),
        )
        if type(total) is not int or total <= 0:
            missing += 1
        else:
            tokens += total
    return dict(
        tasks=len(timings),
        metering_complete=complete,
        metered_tokens=measured_tokens if complete else None,
        estimated_tokens=estimated if complete else None,
        unpriced_tokens=unpriced if complete else None,
        cost_cny_per_success=(
            str(cost / successes) if complete and not unpriced and successes else None
        ),
        metered_tokens_per_success=(
            round(measured_tokens / successes, 1) if complete and successes else None
        ),
        task_p95_seconds=round(sorted(timings)[math.ceil(0.95 * len(timings)) - 1], 3),
        reported_model_tokens=tokens,
        rounds_without_usage=missing,
        model_tokens_per_success=(
            round(tokens / successes, 1) if successes and not missing else None
        ),
    )
