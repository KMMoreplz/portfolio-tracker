"""Verify distinct local browser session namespaces with real Compose interpolation."""
import json
import os
import subprocess
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]


def browser_config(project, *files, profile=None, overrides=None):
    env = {k: v for k, v in os.environ.items() if not k.startswith((
        "COMPOSE_", "LEDGER_DEMO_", "DEV_SESSION_", "BROWSER_ORIGINS"))}
    env.update(overrides or {})
    args = ["docker", "compose", "-p", project, "--env-file", "infra/ledger-demo/compose.env"]
    for file in files:
        args.extend(["-f", file])
    if profile:
        args.extend(["--profile", profile])
    args.extend(["config", "--format", "json"])
    config = json.loads(subprocess.check_output(args, cwd=ROOT, env=env, encoding="utf-8"))
    return config["services"]["portfolio-service"]["environment"]


class LocalSessionConfigTest(unittest.TestCase):
    def test_dev_and_two_named_demos_use_distinct_default_cookie_names_and_exact_origins(self):
        dev = browser_config("session-dev", "docker-compose.yml", "docker-compose.dev.yml", profile="dev")
        a = browser_config("session-demo-a", "compose.ledger-demo.yml")
        b = browser_config("session-demo-b", "compose.ledger-demo.yml", overrides={"LEDGER_DEMO_PORT": "18086"})

        self.assertEqual(set(dev["BROWSER_ORIGINS"].split(",")), {
            "http://localhost:5173", "http://127.0.0.1:5173", "http://localhost:18084", "http://127.0.0.1:18084"})
        for config, port in [(a, 18085), (b, 18086)]:
            self.assertEqual(set(config["BROWSER_ORIGINS"].split(",")), {
                f"http://localhost:{port}", f"http://127.0.0.1:{port}"})
        self.assertEqual(len({dev.get("DEV_SESSION_COOKIE_NAME"), a.get("LEDGER_DEMO_SESSION_COOKIE_NAME"),
                              b.get("LEDGER_DEMO_SESSION_COOKIE_NAME")}), 3)

    def test_parallel_demo_can_set_its_cookie_name_explicitly(self):
        name = "PORTFOLIO_LEDGER_DEMO_practice"
        demo = browser_config("session-demo-explicit", "compose.ledger-demo.yml", overrides={
            "LEDGER_DEMO_PORT": "18087", "LEDGER_DEMO_SESSION_COOKIE_NAME": name})
        self.assertEqual(demo.get("LEDGER_DEMO_SESSION_COOKIE_NAME"), name)


if __name__ == "__main__":
    unittest.main()
