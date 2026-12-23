"""Tests for SecretStore resolution and dedicated Radio OpenAI key policy."""

from __future__ import annotations

import json
import logging
import tempfile
import unittest
from pathlib import Path

from radio_model_service.secrets import SecretSpec, SecretStore, default_provider_specs


class TestSecrets(unittest.TestCase):
    def test_openai_spec_has_no_shared_or_generic_fallback(self) -> None:
        spec = default_provider_specs()["openai"]
        self.assertEqual(spec.env_vars, ("COCKPIT_LIVE_OPENAI_KEY",))
        self.assertEqual(spec.bws_key, "RADIO_OPENAI_API_KEY")
        store = SecretStore(
            environ={"OPENAI_API_KEY": "generic-ignored", "VOICE_TOOLS_OPENAI_KEY": "shared-ignored"},
            bws_projects={},
        )
        self.assertIsNone(store.get(spec))

    def test_env_wins_over_bws_and_bws_is_cached(self) -> None:
        calls = 0

        def fake_bws(cmd, timeout_s):
            nonlocal calls
            calls += 1
            return json.dumps([
                {"key": "OPENROUTER_API_KEY", "value": "or-canary-secret-123"},
                {"key": "GEMINI_API_KEY", "value": "gem-canary-secret-456"},
            ])

        now = [100.0]
        store = SecretStore(
            environ={"GEMINI_API_KEY": "env-gemini-override"},
            bws_projects={"infra": "proj-1"},
            bws_runner=fake_bws,
            cache_ttl_s=60.0,
            clock=lambda: now[0],
        )
        gem_spec = SecretSpec(env_vars=("GEMINI_API_KEY",), bws_project="infra", bws_key="GEMINI_API_KEY")
        or_spec = SecretSpec(env_vars=("OPENROUTER_API_KEY",), bws_project="infra", bws_key="OPENROUTER_API_KEY")

        self.assertEqual(store.get(gem_spec), "env-gemini-override")
        self.assertEqual(calls, 0)
        self.assertEqual(store.get(or_spec), "or-canary-secret-123")
        self.assertEqual(store.get(or_spec), "or-canary-secret-123")
        self.assertEqual(calls, 1)

        self.assertEqual(store.get(or_spec, refresh=True), "or-canary-secret-123")
        self.assertEqual(calls, 2)

    def test_bws_failure_never_logs_secret_or_stdout(self) -> None:
        store = SecretStore(
            environ={},
            bws_projects={"infra": "proj-1"},
            bws_runner=lambda _c, _t: "not-json canary-secret-xyz",
        )
        with self.assertLogs("radio_model_service.secrets", level=logging.WARNING) as captured:
            self.assertIsNone(store.get(SecretSpec(bws_project="infra", bws_key="K")))
        joined = "\n".join(captured.output)
        self.assertNotIn("canary-secret-xyz", joined)

    def test_load_client_keys_from_file_env_and_bws(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            kf = Path(tmp) / "keys"
            kf.write_text("# comment\ns10=file-key-s10\n", encoding="utf-8")
            kf.chmod(0o600)
            store = SecretStore(
                environ={"RADIO_MODEL_CLIENT_KEYS": "mac:env-key-mac"},
                bws_projects={"infra": "p1"},
                bws_runner=lambda _c, _t: json.dumps([{"key": "RADIO_S10", "value": "bws-key-1"}]),
                client_keys_file=kf,
                client_key_bws_specs=[("s10-bws", "infra", "RADIO_S10")],
            )
            keys = store.load_client_keys()
            self.assertEqual(keys["mac"], "env-key-mac")
            self.assertEqual(keys["s10"], "file-key-s10")
            self.assertEqual(keys["s10-bws"], "bws-key-1")


if __name__ == "__main__":
    unittest.main()
