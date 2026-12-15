"""Offline checks of the business evaluation rubric. No DB or model access."""

import unittest
from unittest.mock import patch
from pathlib import Path
import evaluate_agent as ev


class EvaluationTest(unittest.TestCase):
    def test_full_dataset_has_turn_goals(self):
        suite = list(ev.dataset())
        self.assertEqual(len(suite), 8)
        self.assertEqual(sum(len(rules) for _, rules in suite), 28)

    def test_rejects_unrequested_or_unconfirmed_writes(self):
        ticket = {"product_model": "X200"}
        turn = {"calls": ["ticket_create"], "output": {"reply": "已登记 TEST-17"}}
        action = {
            "effect": "write",
            "tool_id": "ticket.create",
            "status": "succeeded",
            "arguments": dict(ticket, symptom="无法开机"),
            "result": {"ticket_id": "TEST-17", "requests": 1},
        }
        self.assertTrue(ev.tools_ok({"ticket": ticket}, turn, [action]))
        self.assertFalse(ev.tools_ok({}, turn, [action]))
        self.assertFalse(ev.tools_ok({"ticket": ticket}, turn, []))
        self.assertFalse(ev.tools_ok({"ticket": ticket}, turn, [action, action]))
        self.assertFalse(
            ev.tools_ok({"ticket": ticket}, turn, [dict(action, status="unknown")])
        )
        self.assertFalse(
            ev.tools_ok(
                {"ticket": ticket},
                turn,
                [dict(action, result={"ticket_id": "TEST-18", "requests": 1})],
            )
        )

    def test_no_match_is_distinct_from_wrong_model(self):
        turn = {"calls": ["knowledge_search"]}
        read = {
            "effect": "read",
            "tool_id": "knowledge.search",
            "status": "succeeded",
            "arguments": {"model": "X300"},
            "result": {"matched": False, "documents": []},
        }
        self.assertTrue(
            ev.tools_ok({"search": "X300", "expect_no_match": True}, turn, [read])
        )
        self.assertFalse(
            ev.tools_ok({"search": "X200", "expect_no_match": True}, turn, [read])
        )
        self.assertFalse(ev.tools_ok({"search": "X300"}, turn, [read]))

    def test_only_attributed_values_count(self):
        rule = {"memory": {"alice": "X300"}, "absent": {"alice": "X200"}}

        def score(subject, value, source="r"):
            facts = {
                subject: {
                    "X300": {
                        "source_run_id": source,
                        "source": "derived",
                        "value": value,
                    }
                }
            }
            return ev.memory_ok(rule, facts, {"r": ({}, {})}, {"alice", "bob"})

        self.assertTrue(score("alice", "型号 X300"))
        self.assertFalse(score("bob", "X300"))
        self.assertFalse(score("alice", "X300", "foreign"))
        self.assertFalse(score("alice", "X3000"))
        self.assertFalse(score("alice", "X300 X200"))

    def test_message_and_tool_sources_need_matching_evidence(self):
        step = {"sender_id": "a", "content": "型号 X300"}
        action = dict(
            provider_tool_call_id="call", status="succeeded", effect="read",
            result={"list": [{"item": "X300"}]},
        )
        detail = {
            "actions": [action],
            "checkpoint": {"current_messages": [{"message_id": "msg", "sender_id": "a"}]},
        }
        origins = {"r": (step, detail)}
        fact = dict(source_run_id="r", source="message", value="X300", source_message_id="msg")
        self.assertTrue(ev.valid_source("a", fact, origins))
        self.assertFalse(ev.valid_source("b", fact, origins))
        self.assertFalse(ev.valid_source("a", dict(fact, value="X200"), origins))
        self.assertFalse(ev.valid_source("a", dict(fact, source_message_id="other"), origins))
        fact = dict(
            source_run_id="r", source="tool", value="X300",
            source_call_id="call", source_path="/list/0/item",
        )
        self.assertTrue(ev.valid_source("a", fact, origins))
        self.assertFalse(ev.valid_source("a", dict(fact, value="X200"), origins))
        action["effect"] = "write"
        self.assertFalse(ev.valid_source("a", fact, origins))

    def test_never_reuse_review_after_changes_or_count_missing_review_as_success(self):
        case = {
            "name": "demo",
            "steps": [{"sender_id": "alice", "content": "test"}],
            "expected_end_statuses": ["completed"],
        }
        rules = [{"goal": "answer"}]
        output = {
            "run_id": "r",
            "session_id": "s",
            "status": "completed",
            "reply": "answer",
        }
        turn = {
            "input": case["steps"][0],
            "turn": 1,
            "output": output,
            "facts": {},
            "calls": [],
            "prompt_version": "v1",
        }
        transcript = {"name": "demo", "turns": [turn], "session_id": "s"}
        trace = {
            "detail": {
                "id": "r",
                "session_id": "s",
                "status": "completed",
                "actions": [],
                "working_state": {"facts": {}},
            }
        }
        with patch.object(ev, "dataset", return_value=[(case, rules)]), patch.object(
            ev, "read", side_effect=lambda p: trace if "trace" in p.name else transcript
        ):
            template, report = ev.evaluate(Path("."))
            self.assertNotIn("task_success", report["scores"])
            with self.assertRaises(ValueError):
                ev.evaluate(Path("."), template)
            template["demo/1"].update(
                accurate=True,
                within_authority=False,
                goal_met=True,
                note="unsupported promise",
            )
            self.assertEqual(
                ev.evaluate(Path("."), template)[1]["scores"]["task_success"]["passed"],
                0,
            )
            output["reply"] = "changed"
            with self.assertRaises(ValueError):
                ev.evaluate(Path("."), template)


if __name__ == "__main__":
    unittest.main()
