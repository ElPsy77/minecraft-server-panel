import json
import os
import unittest
from unittest.mock import MagicMock, patch

import importlib.util
from pathlib import Path

LAMBDA_PATH = Path(__file__).resolve().parent.parent / "deploy" / "lambda" / "ec2_controller.py"


def load_lambda():
    spec = importlib.util.spec_from_file_location("ec2_controller", LAMBDA_PATH)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class TestEc2Controller(unittest.TestCase):
    def setUp(self):
        self.mod = load_lambda()
        self.env = {"INSTANCE_ID": "i-0123456789abcdef0", "LAMBDA_SECRET": "top-secret-key"}

    def _event(self, action, secret="top-secret-key", method="POST"):
        headers = {"x-lambda-secret": secret} if secret is not None else {}
        return {
            "requestContext": {"http": {"method": method}},
            "headers": headers,
            "body": json.dumps({"action": action}),
        }

    def test_rejects_missing_or_wrong_secret(self):
        ec2 = MagicMock()
        with patch.dict(os.environ, self.env, clear=True):
            res_missing = self.mod.lambda_handler(self._event("status", secret=None), None, ec2_client=ec2)
            res_wrong = self.mod.lambda_handler(self._event("status", secret="wrong"), None, ec2_client=ec2)
        self.assertEqual(res_missing["statusCode"], 401)
        self.assertEqual(res_wrong["statusCode"], 401)
        ec2.describe_instances.assert_not_called()

    def test_fails_closed_when_env_secret_blank(self):
        ec2 = MagicMock()
        with patch.dict(os.environ, {"INSTANCE_ID": "i-123", "LAMBDA_SECRET": ""}, clear=True):
            res = self.mod.lambda_handler(self._event("status", secret=""), None, ec2_client=ec2)
        self.assertEqual(res["statusCode"], 500)

    def test_status_returns_state_and_public_ip(self):
        ec2 = MagicMock()
        ec2.describe_instances.return_value = {
            "Reservations": [{
                "Instances": [{
                    "State": {"Name": "running"},
                    "PublicIpAddress": "54.10.20.30",
                }]
            }]
        }
        with patch.dict(os.environ, self.env, clear=True):
            res = self.mod.lambda_handler(self._event("status"), None, ec2_client=ec2)
        self.assertEqual(res["statusCode"], 200)
        body = json.loads(res["body"])
        self.assertTrue(body["ok"])
        self.assertEqual(body["state"], "running")
        self.assertEqual(body["publicIp"], "54.10.20.30")

    def test_wake_starts_stopped_instance_and_handles_stopping_conflict(self):
        ec2 = MagicMock()
        ec2.describe_instances.return_value = {
            "Reservations": [{"Instances": [{"State": {"Name": "stopped"}}]}]
        }
        with patch.dict(os.environ, self.env, clear=True):
            res = self.mod.lambda_handler(self._event("wake"), None, ec2_client=ec2)
        self.assertEqual(res["statusCode"], 200)
        self.assertEqual(json.loads(res["body"])["state"], "pending")
        ec2.start_instances.assert_called_once_with(InstanceIds=["i-0123456789abcdef0"])

        ec2.reset_mock()
        ec2.describe_instances.return_value = {
            "Reservations": [{"Instances": [{"State": {"Name": "stopping"}}]}]
        }
        with patch.dict(os.environ, self.env, clear=True):
            res_stopping = self.mod.lambda_handler(self._event("wake"), None, ec2_client=ec2)
        self.assertEqual(res_stopping["statusCode"], 409)
        ec2.start_instances.assert_not_called()

    def test_wake_is_idempotent_when_already_running(self):
        ec2 = MagicMock()
        ec2.describe_instances.return_value = {
            "Reservations": [{"Instances": [{"State": {"Name": "running"}, "PublicIpAddress": "1.2.3.4"}]}]
        }
        with patch.dict(os.environ, self.env, clear=True):
            res = self.mod.lambda_handler(self._event("wake"), None, ec2_client=ec2)
        self.assertEqual(res["statusCode"], 200)
        self.assertEqual(json.loads(res["body"])["state"], "running")
        ec2.start_instances.assert_not_called()

    def test_force_stop_calls_stop_instances(self):
        ec2 = MagicMock()
        with patch.dict(os.environ, self.env, clear=True):
            res = self.mod.lambda_handler(self._event("force_stop"), None, ec2_client=ec2)
        self.assertEqual(res["statusCode"], 200)
        self.assertEqual(json.loads(res["body"])["state"], "stopping")
        ec2.stop_instances.assert_called_once_with(InstanceIds=["i-0123456789abcdef0"])


if __name__ == "__main__":
    unittest.main()
