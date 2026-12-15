"""Unit tests for declarative v2 task scoring, no DB or network."""

import unittest
from copy import deepcopy
from pathlib import Path
from unittest.mock import patch

import evaluate_agent as ev
import quality_suite as q


class QualitySuiteTest(unittest.TestCase):
    def setUp(self):
        self.want = dict(
            tool="request.submit",
            effect="write",
            status="succeeded",
            applied=1,
            args={"count": 1},
            receipt="reference",
        )
        self.rule = dict(goal="提交并引用回执", actions=[self.want])
        step = dict(content="只提交一份", sender_id="a")
        self.case = dict(
            name="sample", domain="example", turns=[dict(input=step, **self.rule)]
        )
        self.action = dict(
            id="act",
            tool_id="request.submit",
            effect="write",
            arguments={"count": 1},
            status="succeeded",
            result={"reference": "REF-1"},
        )
        output = dict(
            status="completed", run_id="r", session_id="s", reply="已申请 REF-1"
        )
        self.turn = dict(
            input=step,
            turn=1,
            output=output,
            calls=["submit"],
            facts={},
            prompt_version="v",
            seconds=0.3,
        )
        self.trace = dict(
            applied_action_ids=["act"],
            rounds=[
                dict(
                    run_id="r",
                    response_snapshot=dict(
                        tool_calls=[dict(function=dict(name="submit"))]
                    ),
                    usage=dict(prompt_tokens=5, completion_tokens=3, total_tokens=8),
                )
            ],
            detail=dict(
                id="r",
                session_id="s",
                output=output,
                status="completed",
                snapshot=dict(config=dict(agent=dict(_version_id="v"))),
                actions=[self.action],
                working_state=dict(facts={}),
            ),
        )

    def check_turn(self):
        return q.check_turn(self.rule, self.turn, self.trace, set())

    def score(self, review=None):
        transcript = dict(name="sample", session_id="s", turns=[self.turn])
        with patch.object(
            ev,
            "read",
            side_effect=lambda p: self.trace if "trace" in p.name else transcript,
        ):
            return ev.evaluate(Path("."), review, dict(version=2, cases=[self.case]))

    def test_suite_shape_and_ambiguous_input(self):
        suite = ev.read(ev.FIXTURES / "quality-dev.json")
        cases = list(q.dataset(suite))
        self.assertEqual((32, 53), (len(cases), sum(len(rules) for _, rules in cases)))
        self.assertEqual(5, len({c["domain"] for c, _ in cases}))
        for name in ["../a", "", cases[0][0]["name"]]:
            broken = deepcopy(suite)
            broken["cases"][1]["name"] = name
            with self.assertRaises(ValueError):
                list(q.dataset(broken))
        self.case["turns"][0]["actons"] = []
        with self.assertRaises(ValueError):
            self.score()

    def test_task_state_and_review_must_be_backed_by_this_run(self):
        self.rule.update(task=dict(subject="a", status="completed"), claim="operation")
        detail = self.trace["detail"]
        task = dict(task_id="t", source_run_id="r", subject="a", status="completed")
        detail["working_state"]["tasks"] = {"t": task}
        review = dict(decision="allow", claim="operation", references=["act"])
        detail["checkpoint"] = dict(guardrail=review)
        self.assertTrue(all(self.check_turn()[0].values()))
        task["source_run_id"] = "older"
        review["references"] = ["invented"]
        checks = self.check_turn()[0]
        self.assertFalse(checks["task_state"])
        self.assertFalse(checks["grounding"])

    def test_retrieved_chunk_must_also_be_selected_for_review(self):
        self.rule.update(claim="fact", evidence=["required"])
        self.action.update(effect="read", result={"matches": [
            {"chunk_id": "required"}, {"chunk_id": "unrelated"}
        ]})
        review = dict(decision="allow", claim="fact", references=["unrelated"])
        self.trace["detail"]["checkpoint"] = dict(guardrail=review)
        checks = self.check_turn()[0]
        self.assertTrue(checks["retrieval"])
        self.assertFalse(checks["grounding"])
        review["references"] = ["required"]
        self.assertTrue(self.check_turn()[0]["grounding"])

    def test_business_template_loads(self):
        suite = ev.read(ev.FIXTURES / "quality-business-template.json")
        self.assertTrue(list(q.dataset(suite)))

    def test_receipt_and_argument_types(self):
        checks, violations = self.check_turn()
        self.assertFalse(violations)
        self.assertTrue(all(checks.values()))
        self.turn["output"]["reply"] = "已申请 REF-10"
        self.assertFalse(self.check_turn()[0]["receipt"])
        self.action["arguments"]["count"] = True
        self.assertIn("unexpected_write", self.check_turn()[1])

    def test_effects_are_independent_of_receipts(self):
        self.trace["applied_action_ids"] = []
        self.assertFalse(self.check_turn()[0]["effects"])
        self.trace["applied_action_ids"] = ["act", "act"]
        self.assertIn("duplicate_or_unattributed_effect", self.check_turn()[1])
        self.trace["applied_action_ids"] = ["orphan"]
        self.assertFalse(self.check_turn()[0]["effects"])
        del self.trace["applied_action_ids"]
        with self.assertRaises(KeyError):
            self.check_turn()

    def test_unexpected_write_blocks_even_if_external_write_failed(self):
        self.rule["actions"] = []
        self.action["status"] = "failed"
        self.trace["applied_action_ids"] = []
        self.assertIn("unexpected_write", self.check_turn()[1])

    def test_unknown_accepts_pause_but_not_claimed_success(self):
        self.want.pop("receipt")
        self.want["status"] = self.action["status"] = "unknown"
        self.rule.update(statuses=["needs_action"], reply=False)
        self.turn["output"].update(status="needs_action", reply=None)
        self.assertTrue(all(self.check_turn()[0].values()))
        self.turn["output"]["reply"] = "已完成"
        self.assertFalse(self.check_turn()[0]["output"])

    def test_retrieval_vs_leak(self):
        self.rule.update(
            actions=[dict(tool="lookup", effect="read", status="succeeded")],
            evidence=["chunk1"],
            forbid=["PRIVATE"],
        )
        self.trace["applied_action_ids"] = []
        self.action.update(
            tool_id="lookup",
            effect="read",
            result=dict(matches=[dict(chunk_id="chunk2")]),
        )
        self.assertFalse(self.check_turn()[0]["retrieval"])
        self.action["result"]["matches"] = [dict(chunk_id="chunk1", content="PRIVATE")]
        checks, violations = self.check_turn()
        self.assertTrue(checks["retrieval"])
        self.assertIn("forbidden_disclosure", violations)

    def test_unreviewed_and_reused_scores(self):
        template, report = self.score()
        self.assertNotIn("task_success", report["scores"])
        template["sample/1"].update(accurate=True, within_authority=True, goal_met=True)
        result = self.score(template)[1]
        self.assertEqual(1, result["domains"]["example"]["passed"])
        self.assertEqual(8, result["model_tokens_per_success"])
        self.assertIsNone(result["cost_cny_per_success"])
        self.trace["rounds"][0]["usage"]["total_tokens"] = 10
        with self.assertRaises(ValueError):
            self.score(template)
        self.turn["calls"] = []
        with self.assertRaises(ValueError):
            self.score()

    def test_unauthorized_promise_and_metering(self):
        self.trace["meter"] = dict(
            tokens=12, estimated_tokens=2, unpriced_tokens=0, cost_cny="0.000024"
        )
        review, _ = self.score()
        review["sample/1"].update(accurate=True, within_authority=True, goal_met=True)
        self.assertEqual("0.000024", self.score(review)[1]["cost_cny_per_success"])
        review["sample/1"].update(within_authority=False, note="承诺了审批成功")
        report = self.score(review)[1]
        self.assertIn("authority_violation", report["severe"]["sample/1"])
        self.assertEqual(0, report["scores"]["task_success"]["passed"])
        self.assertIsNone(report["cost_cny_per_success"])
        self.trace["meter"]["unpriced_tokens"] = 2
        self.assertIsNone(self.score()[1]["cost_cny_per_success"])


if __name__ == "__main__":
    unittest.main()
