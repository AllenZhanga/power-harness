"""Actual configuration preview shares runtime resolution and never starts a run."""

from pathlib import Path
from importlib.machinery import SourceFileLoader
import json, subprocess, unittest

s = SourceFileLoader("s", str(Path(__file__).with_name("api-smoke.py"))).load_module()


class PreviewTests(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.c = s.Client()
        cls.c.login()

    def test_preview_direct_persona_prompt_skill_and_variables_without_execution(self):
        skill, _, _ = self.c.config(
            "skill",
            {
                "name": "preview-skill",
                "description": "INDEX_SOURCE",
                "instructions": "BODY_LAZY",
                "resources": {"references/example.md": "RESOURCE_SOURCE"},
            },
        )
        query = "SELECT (SELECT COUNT(*) FROM iris_session),(SELECT COUNT(*) FROM iris_run),(SELECT COUNT(*) FROM iris_model_call),(SELECT COUNT(*) FROM iris_action),(SELECT COUNT(*) FROM iris_config_version);"

        def counts():
            return subprocess.check_output(
                [
                    str(s.ROOT / "scripts/docker.sh"),
                    "exec",
                    "iris-dev-mysql",
                    "mysql",
                    "-uroot",
                    "-piris_dev_root",
                    "iris",
                    "-Nse",
                    query,
                ],
                stderr=subprocess.DEVNULL,
                text=True,
            )

        before = counts()
        out = self.c.admin(
            "/config-previews/agent",
            {
                "document": {
                    "persona": "PERSONA_SOURCE",
                    "instructions": "DRAFT_SOURCE {{variables.office}}",
                    "variables": {"office": "上海"},
                    "model": "mock",
                    "skills": [skill],
                    "tools": ["knowledge.search"],
                    "reply_instructions": "STYLE_SOURCE",
                }
            },
        )
        self.assertEqual(counts(), before)
        self.assertEqual(out["agent"]["persona"], "PERSONA_SOURCE")
        self.assertEqual(out["tools"][0]["_config_key"], "knowledge.search")
        self.assertNotIn("scenario", out)
        self.assertNotIn("prompt", out)
        request = out["request_preview"]
        self.assertIn("上海", json.dumps(request, ensure_ascii=False))
        self.assertNotIn("BODY_LAZY", json.dumps(request))
        self.assertEqual(
            out["skills"][0]["resources"]["references/example.md"], "RESOURCE_SOURCE"
        )

    def test_invalid_dependency_and_public_access_are_rejected(self):
        self.c.admin(
            "/config-previews/agent",
            {
                "document": {
                    "instructions": "preview",
                    "model": "nonexistent-preview-model",
                }
            },
            expected=422,
        )
        self.c.call(
            "/admin/v1/config-previews/agent",
            {"document": {"instructions": "preview", "model": "mock"}},
            auth=False,
            expected=[401, 403],
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)
