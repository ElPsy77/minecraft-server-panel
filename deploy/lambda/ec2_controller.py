import hmac
import json
import os
from datetime import datetime, timezone


def _response(status_code, payload):
    return {
        "statusCode": status_code,
        "headers": {
            "Content-Type": "application/json; charset=utf-8",
            "Cache-Control": "no-store",
        },
        "body": json.dumps(payload, ensure_ascii=False),
    }


def _header(headers, name):
    if not headers:
        return ""
    target = name.lower()
    for key, value in headers.items():
        if key.lower() == target:
            return str(value)
    return ""


def _describe(ec2, instance_id):
    resp = ec2.describe_instances(InstanceIds=[instance_id])
    reservations = resp.get("Reservations") or []
    if not reservations or not reservations[0].get("Instances"):
        raise RuntimeError(f"EC2 instance {instance_id} not found")
    inst = reservations[0]["Instances"][0]
    state = (inst.get("State") or {}).get("Name", "unknown")
    public_ip = inst.get("PublicIpAddress") or ""
    launch_time = inst.get("LaunchTime")
    if isinstance(launch_time, datetime):
        launch_str = launch_time.astimezone(timezone.utc).isoformat()
    else:
        launch_str = str(launch_time) if launch_time else ""
    return state, public_ip, launch_str


def lambda_handler(event, context, ec2_client=None):
    instance_id = os.environ.get("INSTANCE_ID", "").strip()
    expected_secret = os.environ.get("LAMBDA_SECRET", "").strip()
    if not instance_id or not expected_secret:
        return _response(500, {"error": "Lambda is not configured (INSTANCE_ID / LAMBDA_SECRET missing)"})

    provided = _header(event.get("headers"), "x-lambda-secret")
    if not provided or not hmac.compare_digest(provided.encode("utf-8"), expected_secret.encode("utf-8")):
        return _response(401, {"error": "Unauthorized"})

    method = ((event.get("requestContext") or {}).get("http") or {}).get("method", "POST").upper()
    if method != "POST":
        return _response(405, {"error": "Method not allowed"})

    raw_body = event.get("body") or "{}"
    if event.get("isBase64Encoded"):
        import base64
        raw_body = base64.b64decode(raw_body).decode("utf-8", errors="replace")

    try:
        payload = json.loads(raw_body)
    except json.JSONDecodeError:
        return _response(400, {"error": "Invalid JSON"})

    action = str(payload.get("action") or "status").strip().lower()

    if ec2_client is None:
        import boto3
        ec2_client = boto3.client("ec2")

    try:
        if action == "status":
            state, public_ip, launch_time = _describe(ec2_client, instance_id)
            return _response(200, {
                "ok": True,
                "state": state,
                "publicIp": public_ip,
                "launchTime": launch_time,
            })

        if action == "wake":
            state, public_ip, launch_time = _describe(ec2_client, instance_id)
            if state == "stopped":
                ec2_client.start_instances(InstanceIds=[instance_id])
                return _response(200, {"ok": True, "state": "pending", "waking": True, "publicIp": ""})
            if state in ("pending", "running"):
                return _response(200, {"ok": True, "state": state, "waking": state == "pending", "publicIp": public_ip, "launchTime": launch_time})
            if state in ("stopping", "shutting-down"):
                return _response(409, {
                    "error": "Сервер сейчас завершает работу. Подождите 15–20 секунд и попробуйте снова.",
                    "state": state,
                })
            return _response(409, {"error": f"Невозможно запустить сервер из состояния {state}", "state": state})

        if action == "force_stop":
            ec2_client.stop_instances(InstanceIds=[instance_id])
            return _response(200, {"ok": True, "state": "stopping"})

        return _response(400, {"error": f"Unknown action: {action}"})
    except Exception as exc:
        return _response(500, {"error": f"EC2 API error: {exc}"})
