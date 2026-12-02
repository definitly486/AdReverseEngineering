
#!/usr/bin/env python3
"""
AdCoin session helper.

Commands:
  send-code    Send email verification code
  login-email  Login using email verification code
  login        Login using Yandex / Google / Apple token
  save-token   Save an existing access token
  status       Show session information
  balance      Print ONLY current balance
  api          Call API6 endpoint
  get-user     Call recovered user endpoint
  list-endpoints
"""

from __future__ import annotations

import argparse
import json
import sys
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

try:
    import requests
except ImportError:
    print("pip install requests", file=sys.stderr)
    raise SystemExit(1)


# ---------------------------------------------------------------------------
# Configuration
# ---------------------------------------------------------------------------

DEFAULT_API6 = "https://adcoinapi.su"
DEFAULT_API = "https://api.adcoinapp.com"

DEFAULT_STATE = (
    Path.home() / ".config" / "adcoin" / "session.json"
)

DEFAULT_LOGIN_URL = "https://api.adcoinapp.com/login/yandex"

SEND_CODE_URL = "https://api.adcoinapp.com/login/sendCode"
VALIDATE_CODE_URL = "https://api.adcoinapp.com/login/validateCode"

USER_AGENT = "ktor-client"
APP_VERSION_NAME = "2.0.0"
APP_VERSION_CODE = "1"


API6_PATHS = {
    "get_messages": "/API6/chat/get_messages.php",
    "send_text": "/API6/chat/SendTextMessage.php",
    "send_image": "/API6/chat/SendImageMessage.php",
    "delete_message": "/API6/chat/delete_message.php",
    "block_user": "/API6/chat/BlockUser.php",
    "warn_user": "/API6/chat/WarnUser.php",
    "permission": "/API6/chat/GetPermissionLevel.php",
    "report_message": "/API6/chat/report_message.php",

    "clan_get_messages": "/API6/clans/chat/get_messages.php",
    "clan_send_text": "/API6/clans/chat/send_text_message.php",
    "clan_send_image": "/API6/clans/chat/send_image_message.php",
    "clan_delete_message": "/API6/clans/chat/delete_message.php",
    "clan_permission": "/API6/clans/chat/get_permission_level.php",
    "clan_info": "/API6/clans/chat/get_clan_info_for_chat.php",

    "support_get_messages": "/API6/support/get_messages.php",
    "support_send": "/API6/support/sendMessage.php",
    "support_send_image": "/API6/support/SendImageMessage.php",
    "support_status": "/API6/support/GetChatStatusUser2.php",
    "support_permission": "/API6/support/get_user_permission.php",
    "support_rating": "/API6/support/SendRating.php",
}


# ---------------------------------------------------------------------------
# HTTP / Session
# ---------------------------------------------------------------------------

def build_session(access_token: str | None = None) -> requests.Session:
    session = requests.Session()

    session.headers.update({
        "Accept": "application/json",
        "User-Agent": USER_AGENT,
        "Content-Type": "application/json",
    })

    if access_token:
        session.headers["Authorization"] = f"Bearer {access_token}"
        session.headers["X-Access-Token"] = access_token

    return session


def mask(value: str, keep: int = 4) -> str:
    value = (value or "").strip()

    if len(value) <= keep * 2:
        return "***"

    return (
        value[:keep]
        + "*" * (len(value) - keep * 2)
        + value[-keep:]
    )


def save_state(path: Path, data: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)

    path.write_text(
        json.dumps(data, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )

    try:
        path.chmod(0o600)
        path.parent.chmod(0o700)
    except OSError:
        pass


def load_state(path: Path) -> dict[str, Any]:
    if not path.is_file():
        raise SystemExit(
            f"No session at {path}.\n"
            "Run login-email or save-token first."
        )

    return json.loads(path.read_text(encoding="utf-8"))


def request_json(
    session: requests.Session,
    method: str,
    url: str,
    *,
    json_body: dict[str, Any] | None = None,
    form_body: dict[str, str] | None = None,
    timeout: tuple[float, float] = (15, 45),
) -> Any:

    headers = {}

    if json_body is not None:
        headers["Content-Type"] = "application/json"

    if form_body is not None:
        headers["Content-Type"] = "application/x-www-form-urlencoded"

    response = session.request(
        method,
        url,
        json=json_body,
        data=form_body,
        headers=headers,
        timeout=timeout,
    )

    if not response.ok:
        print(
            f"HTTP {response.status_code} {method} {url}",
            file=sys.stderr,
        )

        try:
            print(
                json.dumps(
                    response.json(),
                    ensure_ascii=False,
                    indent=2,
                ),
                file=sys.stderr,
            )
        except ValueError:
            print(response.text[:2000], file=sys.stderr)

        response.raise_for_status()

    if not response.content:
        return None

    try:
        return response.json()
    except ValueError:
        return {"_raw": response.text[:4000]}


# ---------------------------------------------------------------------------
# Save token
# ---------------------------------------------------------------------------

def cmd_save_token(args: argparse.Namespace) -> int:

    token = (args.token or "").strip()

    if not token:
        print("token is required", file=sys.stderr)
        return 2

    state = {
        "access_token": token,
        "can_enter_ref_code": None,
        "source": "manual",
        "saved_at": datetime.now(timezone.utc).isoformat(),
        "api6_base": args.api6_base.rstrip("/"),
        "api_base": args.api_base.rstrip("/"),
    }

    save_state(args.state, state)

    print(f"Saved accessToken={mask(token)}")

    return 0


# ---------------------------------------------------------------------------
# Email login
# ---------------------------------------------------------------------------

def cmd_send_code(args: argparse.Namespace) -> int:

    email = (args.email or "").strip()

    if not email or "@" not in email:
        print("Valid --email is required", file=sys.stderr)
        return 2

    session = build_session()

    result = request_json(
        session,
        "POST",
        args.send_code_url,
        json_body={"email": email},
    )

    print(json.dumps(result, ensure_ascii=False, indent=2))

    if isinstance(result, dict) and result.get("status") is True:
        print(
            f"\nCode sent. Run:\n"
            f"python3 adcoin_login.py login-email "
            f"--email {email!r} --code CODE"
        )
        return 0

    return 1


def cmd_login_email(args: argparse.Namespace) -> int:

    email = (args.email or "").strip()
    code = (args.code or "").strip()

    if not email or "@" not in email:
        print("Valid --email is required", file=sys.stderr)
        return 2

    if not code:
        print("--code is required", file=sys.stderr)
        return 2

    device_id = args.device_id or str(uuid.uuid4())
    advertising_id = args.advertising_id or str(uuid.uuid4())

    body = {
        "email": email,
        "code": code,
        "referrer": args.referrer,
        "deviceId": device_id,
        "advertisingId": advertising_id,
    }

    session = build_session()

    result = request_json(
        session,
        "POST",
        args.validate_url,
        json_body=body,
    )

    access = None
    can_ref = None

    if isinstance(result, dict):
        access = (
            result.get("accessToken")
            or result.get("access_token")
        )

        can_ref = result.get("canEnterRefCode")

        if can_ref is None:
            can_ref = result.get("can_enter_ref_code")

    if not access:
        print("No accessToken in response", file=sys.stderr)
        print(json.dumps(result, ensure_ascii=False, indent=2), file=sys.stderr)
        return 1

    state = {
        "access_token": access,
        "can_enter_ref_code": can_ref,
        "source": "email",
        "email": email,
        "login_url": args.validate_url,
        "device_id": device_id,
        "advertising_id": advertising_id,
        "referrer": args.referrer,
        "raw_response": result,
        "saved_at": datetime.now(timezone.utc).isoformat(),
        "api6_base": args.api6_base.rstrip("/"),
        "api_base": args.api_base.rstrip("/"),
    }

    save_state(args.state, state)

    print("Login successful")
    print(f"accessToken: {mask(access)}")
    print(f"canEnterRefCode: {can_ref}")
    print(f"Session saved: {args.state}")

    return 0


# ---------------------------------------------------------------------------
# Platform login
# ---------------------------------------------------------------------------

def cmd_login(args: argparse.Namespace) -> int:

    platform_token = (args.platform_token or "").strip()

    if not platform_token:
        print("--platform-token is required", file=sys.stderr)
        return 2

    device_id = args.device_id or str(uuid.uuid4())
    advertising_id = args.advertising_id or str(uuid.uuid4())

    body = {
        "token": platform_token,
        "referrer": args.referrer,
        "deviceId": device_id,
        "advertisingId": advertising_id,
    }

    session = build_session()

    result = request_json(
        session,
        "POST",
        args.login_url,
        json_body=body,
    )

    access = None
    can_ref = None

    if isinstance(result, dict):
        access = (
            result.get("accessToken")
            or result.get("access_token")
        )

        can_ref = result.get("canEnterRefCode")

        if can_ref is None:
            can_ref = result.get("can_enter_ref_code")

    if not access:
        print("No accessToken in response", file=sys.stderr)
        print(json.dumps(result, ensure_ascii=False, indent=2), file=sys.stderr)
        return 1

    state = {
        "access_token": access,
        "can_enter_ref_code": can_ref,
        "source": "platform",
        "login_url": args.login_url,
        "device_id": device_id,
        "advertising_id": advertising_id,
        "referrer": args.referrer,
        "raw_response": result,
        "saved_at": datetime.now(timezone.utc).isoformat(),
        "api6_base": args.api6_base.rstrip("/"),
        "api_base": args.api_base.rstrip("/"),
    }

    save_state(args.state, state)

    print("Login successful")
    print(f"accessToken: {mask(access)}")
    print(f"Session saved: {args.state}")

    return 0


# ---------------------------------------------------------------------------
# Status
# ---------------------------------------------------------------------------

def cmd_status(args: argparse.Namespace) -> int:

    state = load_state(args.state)

    print(json.dumps({
        "state_file": str(args.state),
        "access_token": mask(state.get("access_token", "")),
        "can_enter_ref_code": state.get("can_enter_ref_code"),
        "source": state.get("source"),
        "email": state.get("email"),
        "saved_at": state.get("saved_at"),
        "api6_base": state.get("api6_base", DEFAULT_API6),
        "api_base": state.get("api_base", DEFAULT_API),
        "login_url": state.get("login_url"),
    }, ensure_ascii=False, indent=2))

    return 0


# ---------------------------------------------------------------------------
# BALANCE - ONLY NUMERIC OUTPUT
# ---------------------------------------------------------------------------

def cmd_balance(args: argparse.Namespace) -> int:

    state = load_state(args.state)

    token = state.get("access_token")

    if not token:
        print("Session has no access_token", file=sys.stderr)
        return 2

    api = (
        args.api_base
        or state.get("api_base")
        or DEFAULT_API
    ).rstrip("/")

    device_id = (
        state.get("device_id")
        or str(uuid.uuid4())
    )

    advertising_id = (
        state.get("advertising_id")
        or str(uuid.uuid4())
    )

    session = build_session(token)

    url = f"{api}/adcoin/updateData"

    body = {
        "token": token,
        "deviceId": device_id,
        "advertisingId": advertising_id,
        "messagingToken": None,
    }

    try:
        result = request_json(
            session,
            "POST",
            url,
            json_body=body,
        )

        if isinstance(result, dict) and "cash" in result:
            cash = result["cash"]

            if isinstance(cash, (int, float)):
                print(cash)
                return 0

            if isinstance(cash, str):
                print(cash)
                return 0

        print("Balance unavailable", file=sys.stderr)
        return 1

    except Exception:
        print("Balance unavailable", file=sys.stderr)
        return 1


# ---------------------------------------------------------------------------
# API6
# ---------------------------------------------------------------------------

def cmd_api(args: argparse.Namespace) -> int:

    state = load_state(args.state)
    token = state.get("access_token")

    if not token:
        print("Session has no access_token", file=sys.stderr)
        return 2

    api6 = (
        args.api6_base
        or state.get("api6_base")
        or DEFAULT_API6
    ).rstrip("/")

    name = args.endpoint

    if name not in API6_PATHS:
        print(f"Unknown endpoint: {name}", file=sys.stderr)
        print("Available endpoints:")

        for endpoint in sorted(API6_PATHS):
            print(f"  {endpoint}")

        return 2

    path = API6_PATHS[name]

    if args.clan:
        clan_map = {
            "get_messages": "clan_get_messages",
            "send_text": "clan_send_text",
            "send_image": "clan_send_image",
            "delete_message": "clan_delete_message",
            "permission": "clan_permission",
        }

        if name in clan_map:
            path = API6_PATHS[clan_map[name]]

    url = api6 + path

    session = build_session(token)

    body = {
        "accessToken": token,
        "access_token": token,
        "token": token,
        "user_id": state.get("user_id"),
        "versionName": args.version_name,
        "versionCode": args.version_code,
    }

    if args.extra_json:
        body.update(json.loads(args.extra_json))

    result = request_json(
        session,
        args.method.upper(),
        url,
        json_body=body,
    )

    print(json.dumps(result, ensure_ascii=False, indent=2))

    return 0


# ---------------------------------------------------------------------------
# Get user
# ---------------------------------------------------------------------------

def cmd_get_user(args: argparse.Namespace) -> int:

    state = load_state(args.state)
    token = state.get("access_token")

    if not token:
        print("Session has no access_token", file=sys.stderr)
        return 2

    body = {
        "accessToken": token,
        "versionName": args.version_name,
        "versionCode": args.version_code,
    }

    session = build_session(token)

    result = request_json(
        session,
        "POST",
        args.url,
        json_body=body,
    )

    print(json.dumps(result, ensure_ascii=False, indent=2))

    return 0


# ---------------------------------------------------------------------------
# List endpoints
# ---------------------------------------------------------------------------

def cmd_list_endpoints(_: argparse.Namespace) -> int:

    print("Known API6 endpoints:")

    for name, path in sorted(API6_PATHS.items()):
        print(f"  {name:24} {path}")

    print("\nMain API:")
    print("  POST adcoin/updateData")
    print("  GET  user/ownProfile/fullStats/get/{token}")
    print("  GET  withdrawal/methods/get/{token}")

    return 0


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def main() -> int:

    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )

    parser.add_argument(
        "--state",
        type=Path,
        default=DEFAULT_STATE,
    )

    parser.add_argument(
        "--api6-base",
        default=DEFAULT_API6,
    )

    parser.add_argument(
        "--api-base",
        default=DEFAULT_API,
    )

    sub = parser.add_subparsers(
        dest="cmd",
        required=True,
    )

    # Save token
    s = sub.add_parser("save-token")
    s.add_argument("--token", required=True)
    s.set_defaults(func=cmd_save_token)

    # Send email code
    s = sub.add_parser("send-code")
    s.add_argument("--email", required=True)
    s.add_argument("--send-code-url", default=SEND_CODE_URL)
    s.set_defaults(func=cmd_send_code)

    # Email login
    s = sub.add_parser("login-email")
    s.add_argument("--email", required=True)
    s.add_argument("--code", required=True)
    s.add_argument("--validate-url", default=VALIDATE_CODE_URL)
    s.add_argument("--device-id", default="")
    s.add_argument("--advertising-id", default="")
    s.add_argument("--referrer", default="")
    s.set_defaults(func=cmd_login_email)

    # Platform login
    s = sub.add_parser("login")
    s.add_argument("--platform-token", required=True)
    s.add_argument("--login-url", default=DEFAULT_LOGIN_URL)
    s.add_argument("--device-id", default="")
    s.add_argument("--advertising-id", default="")
    s.add_argument("--referrer", default="")
    s.set_defaults(func=cmd_login)

    # Status
    s = sub.add_parser("status")
    s.set_defaults(func=cmd_status)

    # Balance
    s = sub.add_parser("balance")
    s.set_defaults(func=cmd_balance)

    # API6
    s = sub.add_parser("api")
    s.add_argument("endpoint")
    s.add_argument("--clan", action="store_true")
    s.add_argument("--method", default="POST")
    s.add_argument("--extra-json", default="")
    s.add_argument("--version-name", default=APP_VERSION_NAME)
    s.add_argument("--version-code", default=APP_VERSION_CODE)
    s.set_defaults(func=cmd_api)

    # Get user
    s = sub.add_parser("get-user")
    s.add_argument("--url", required=True)
    s.add_argument("--version-name", default=APP_VERSION_NAME)
    s.add_argument("--version-code", default=APP_VERSION_CODE)
    s.set_defaults(func=cmd_get_user)

    # List endpoints
    s = sub.add_parser("list-endpoints")
    s.set_defaults(func=cmd_list_endpoints)

    args = parser.parse_args()

    return args.func(args)


if __name__ == "__main__":

    try:
        raise SystemExit(main())

    except KeyboardInterrupt:
        raise SystemExit(130)
