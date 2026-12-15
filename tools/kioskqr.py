#!/usr/bin/env python3
# /// script
# requires-python = ">=3.10"
# dependencies = ["segno>=1.6,<2"]
# ///
"""Tools for the Neon Kiosk provisioning QR code.

    kioskqr.py hash-pin
    kioskqr.py checksum (--apk FILE | --cert-sha256 HEX) [--hex]
    kioskqr.py build --config FILE --dpc-url URL --checksum CK [options]
    kioskqr.py check-remote --config FILE

Run it with `uv run tools/kioskqr.py ...`. uv reads the dependency list above.
Only `build` needs segno, so the other commands also run with plain Python.

The validation rules must agree with app/src/main/java/org/neonkiosk/KioskConfig.kt
and Pin.kt. The tool is the stricter of the two: it stops a bad config before
it is printed, and the phone tolerates what it can.
"""

from __future__ import annotations

import argparse
import base64
import getpass
import hashlib
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
from pathlib import Path

SCHEMA = 1

PIN_SCHEME = "pbkdf2-sha256"
PIN_ITERATIONS = 200_000
PIN_SALT_BYTES = 16
PIN_HASH_BYTES = 32
PIN_MIN_DIGITS = 4
PIN_MAX_DIGITS = 16

QR_ONLY_KEYS = {
    "pin_hash",
    "neon_package",
    "neon_cert_sha256",
    "config_url",
    "config_token",
    "allow_adb",
    "allow_accounts",
    "user_wifi",
}
REMOTE_KEYS = {
    "neon_apk",
    "dpc_apk",
    "wifi",
    "updates",
    "supported_sdk_max",
    "hide_packages",
    "lock_task_extra_packages",
    "bounce_delay_s",
    "relock_after_s",
    "screen_off_timeout_s",
}

# `build` removes a key that is equal to its default, to keep the QR code small.
DEFAULTS = {
    "neon_package": "com.pupillabs.neoncomp",
    "allow_adb": False,
    "allow_accounts": False,
    "user_wifi": False,
    "wifi": [],
    "updates": {"mode": "postpone", "freeze": []},
    "supported_sdk_max": 37,
    "hide_packages": [],
    "lock_task_extra_packages": [],
    "bounce_delay_s": 3,
    "relock_after_s": 600,
    "screen_off_timeout_s": 600,
}

# The same ranges as KioskConfig.kt. A bounce delay of 0 would leave no time for
# the long-press that opens admin mode.
INT_RANGES = {
    "supported_sdk_max": (1, 10_000),
    "bounce_delay_s": (1, 60),
    "relock_after_s": (30, 86_400),
    "screen_off_timeout_s": (15, 86_400),
}

# Platform limits for freeze periods (SystemUpdatePolicy).
FREEZE_MAX_DAYS = 90
FREEZE_MIN_GAP_DAYS = 60
# The platform counts days in a year that is not a leap year.
DAYS_IN_MONTH = [31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31]

# Version 40 with error correction L, in byte mode.
QR_ABSOLUTE_MAX_BYTES = 2953
DEFAULT_MAX_BYTES = 1500

EXTRA = "android.app.extra.PROVISIONING_"
ADMIN_RECEIVER_CLASS = "org.neonkiosk.AdminReceiver"


def default_app_id() -> str | None:
    """The applicationId of this checkout, from gradle.properties.

    The QR code and the APK must have the same ID, or provisioning fails on
    the phone. Thus the tool does not keep a copy of its own.
    """
    properties = Path(__file__).resolve().parent.parent / "gradle.properties"
    try:
        lines = properties.read_text(encoding="utf-8").splitlines()
    except OSError:
        return None
    for line in lines:
        key, separator, value = line.partition("=")
        if separator and key.strip() == "kioskApplicationId":
            return value.strip()
    return None

HEX_64 = re.compile(r"[0-9a-f]{64}")

# The digest line of `apksigner verify --print-certs`. The prefix depends on
# the build-tools version: "Signer #1 certificate" up to 36, and "V2 Signer:
# certificate" (one line for each signature scheme) from 37. A line that starts
# with "Source Stamp Signer" is the stamp of the app store, not the signing
# certificate.
SIGNER_DIGEST = re.compile(
    r"^(?!Source Stamp)[^\n]*\bSigner\b[^\n]*certificate SHA-256 digest: ([0-9a-fA-F]{64})\s*$", re.M
)
PACKAGE_NAME = re.compile(r"[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+")
CHECKSUM = re.compile(r"[A-Za-z0-9_-]{43}")


class ToolError(Exception):
    """An error that the operator can correct. main() prints it without a traceback."""


# ---- PIN ----


def hash_pin(pin: str, salt: bytes | None = None, iterations: int = PIN_ITERATIONS) -> str:
    """Returns the pin_hash string that Pin.kt verifies."""
    if salt is None:
        salt = secrets.token_bytes(PIN_SALT_BYTES)
    derived = hashlib.pbkdf2_hmac("sha256", pin.encode("utf-8"), salt, iterations, PIN_HASH_BYTES)
    return "$".join(
        [
            PIN_SCHEME,
            str(iterations),
            base64.b64encode(salt).decode("ascii"),
            base64.b64encode(derived).decode("ascii"),
        ]
    )


def pin_hash_problem(value: object) -> str | None:
    if not isinstance(value, str):
        return "must be a string"
    parts = value.split("$")
    if len(parts) != 4 or parts[0] != PIN_SCHEME:
        return f"must have the form {PIN_SCHEME}$<iterations>$<salt b64>$<hash b64>"
    if not parts[1].isdigit() or int(parts[1]) < 1:
        return "has an iteration count that is not a positive integer"
    try:
        salt = base64.b64decode(parts[2], validate=True)
        derived = base64.b64decode(parts[3], validate=True)
    except ValueError:
        return "has a salt or a hash that is not base64"
    if len(salt) != PIN_SALT_BYTES or len(derived) != PIN_HASH_BYTES:
        return f"must have a {PIN_SALT_BYTES}-byte salt and a {PIN_HASH_BYTES}-byte hash"
    return None


def read_pin() -> str:
    if sys.stdin.isatty():
        first = getpass.getpass("New admin PIN: ")
        second = getpass.getpass("New admin PIN again: ")
    else:
        # For scripts: two lines on standard input.
        first = sys.stdin.readline().rstrip("\r\n")
        second = sys.stdin.readline().rstrip("\r\n")
    if first != second:
        raise ToolError("The two entries are different.")
    if not (first.isascii() and first.isdigit() and PIN_MIN_DIGITS <= len(first) <= PIN_MAX_DIGITS):
        raise ToolError(f"The PIN must have {PIN_MIN_DIGITS} to {PIN_MAX_DIGITS} digits and no other characters.")
    return first


# ---- Certificate checksum ----


def normalize_sha256(value: str) -> str | None:
    """apksigner and keytool print digests with colons and in upper case."""
    digest = value.replace(":", "").strip().lower()
    return digest if HEX_64.fullmatch(digest) else None


def find_apksigner() -> str:
    found = shutil.which("apksigner")
    if found:
        return found
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        root = os.environ.get(variable)
        if not root:
            continue
        versions = sorted(
            (p for p in Path(root, "build-tools").glob("*") if p.is_dir()),
            key=lambda p: [int(n) for n in re.findall(r"\d+", p.name)],
            reverse=True,
        )
        for version in versions:
            for name in ("apksigner.bat", "apksigner") if os.name == "nt" else ("apksigner",):
                candidate = version / name
                if candidate.is_file():
                    return str(candidate)
    raise ToolError(
        "apksigner was not found. Add the Android SDK build-tools directory to PATH, or set ANDROID_HOME."
    )


def apk_cert_sha256(apk: Path) -> str:
    if not apk.is_file():
        raise ToolError(f"{apk} is not a file.")
    result = subprocess.run(
        [find_apksigner(), "verify", "--print-certs", str(apk)],
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode != 0:
        raise ToolError(f"apksigner failed:\n{result.stdout}{result.stderr}".rstrip())
    digests = sorted({d.lower() for d in SIGNER_DIGEST.findall(result.stdout)})
    if len(digests) != 1:
        raise ToolError(
            f"Expected one signing certificate in {apk.name}, found {len(digests)}. "
            "Find the digest in this apksigner output and use --cert-sha256:\n"
            f"{result.stdout}".rstrip()
        )
    return digests[0]


def to_checksum(hex_digest: str) -> str:
    """The form that PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM takes: base64url with no padding."""
    return base64.urlsafe_b64encode(bytes.fromhex(hex_digest)).rstrip(b"=").decode("ascii")


# ---- Config validation ----


class Validator:
    def __init__(self) -> None:
        self.errors: list[str] = []
        self.warnings: list[str] = []

    def error(self, path: str, message: str) -> None:
        self.errors.append(f"{path}: {message}")

    def is_int(self, value: object) -> bool:
        # bool is a subclass of int in Python, but true is not a number in JSON.
        return isinstance(value, int) and not isinstance(value, bool)

    def string(self, value: object, path: str) -> bool:
        if isinstance(value, str) and value:
            return True
        self.error(path, "must be a non-empty string")
        return False

    def https_url(self, value: object, path: str) -> None:
        if self.string(value, path) and not str(value).startswith("https://"):
            self.error(path, "must start with https://")

    def sha256(self, value: object, path: str) -> None:
        if self.string(value, path) and normalize_sha256(str(value)) is None:
            self.error(path, "must be 64 hex digits")

    def known_keys(self, obj: dict, allowed: set[str], path: str) -> None:
        for key in obj:
            if key not in allowed:
                where = f"{path}.{key}" if path else key
                self.error(where, "unknown key")

    def package_list(self, value: object, path: str) -> None:
        if not isinstance(value, list):
            self.error(path, "must be an array")
            return
        for index, item in enumerate(value):
            if not isinstance(item, str) or not PACKAGE_NAME.fullmatch(item):
                self.error(f"{path}[{index}]", "must be a package name")

    def apk_spec(self, value: object, path: str) -> None:
        if not isinstance(value, dict):
            self.error(path, "must be an object")
            return
        self.known_keys(value, {"version_code", "files"}, path)
        version_code = value.get("version_code")
        if not self.is_int(version_code) or version_code < 1:
            self.error(f"{path}.version_code", "must be a positive integer")
        files = value.get("files")
        if not isinstance(files, list) or not files:
            self.error(f"{path}.files", "must be a non-empty array. The first entry is the base APK")
            return
        for index, entry in enumerate(files):
            entry_path = f"{path}.files[{index}]"
            if not isinstance(entry, dict):
                self.error(entry_path, "must be an object")
                continue
            self.known_keys(entry, {"url", "sha256"}, entry_path)
            self.https_url(entry.get("url"), f"{entry_path}.url")
            self.sha256(entry.get("sha256"), f"{entry_path}.sha256")

    def wifi(self, value: object) -> None:
        if not isinstance(value, list):
            self.error("wifi", "must be an array")
            return
        seen: set[str] = set()
        for index, entry in enumerate(value):
            path = f"wifi[{index}]"
            if not isinstance(entry, dict):
                self.error(path, "must be an object")
                continue
            ssid = entry.get("ssid")
            if self.string(ssid, f"{path}.ssid"):
                if len(str(ssid).encode("utf-8")) > 32:
                    self.error(f"{path}.ssid", "is longer than 32 bytes")
                if ssid in seen:
                    self.error(f"{path}.ssid", "is in the list two times")
                seen.add(str(ssid))
            security = entry.get("security")
            if security == "open":
                self.known_keys(entry, {"ssid", "security"}, path)
            elif security == "psk":
                self.known_keys(entry, {"ssid", "security", "password"}, path)
                password = entry.get("password")
                if self.string(password, f"{path}.password"):
                    raw_key = re.fullmatch(r"[0-9A-Fa-f]{64}", str(password)) is not None
                    if not raw_key and not 8 <= len(str(password)) <= 63:
                        self.error(f"{path}.password", "must have 8 to 63 characters, or be a key of 64 hex digits")
            elif security == "eap":
                self.known_keys(
                    entry,
                    {"ssid", "security", "eap", "phase2", "identity", "anonymous_identity", "password", "domain", "ca_pem"},
                    path,
                )
                if entry.get("eap") not in ("peap", "ttls"):
                    self.error(f"{path}.eap", "must be peap or ttls")
                if entry.get("phase2") not in ("mschapv2", "pap"):
                    self.error(f"{path}.phase2", "must be mschapv2 or pap")
                self.string(entry.get("identity"), f"{path}.identity")
                self.string(entry.get("password"), f"{path}.password")
                if "anonymous_identity" in entry:
                    self.string(entry["anonymous_identity"], f"{path}.anonymous_identity")
                # Android rejects a PEAP or TTLS network that cannot check the
                # server: it needs a CA certificate and a server domain.
                self.string(entry.get("domain"), f"{path}.domain")
                ca_pem = entry.get("ca_pem")
                if self.string(ca_pem, f"{path}.ca_pem") and "-----BEGIN CERTIFICATE-----" not in str(ca_pem):
                    self.error(f"{path}.ca_pem", "must be a PEM certificate")
            else:
                self.error(f"{path}.security", "must be open, psk or eap")

    def updates(self, value: object) -> None:
        if not isinstance(value, dict):
            self.error("updates", "must be an object")
            return
        self.known_keys(value, {"mode", "freeze"}, "updates")
        if value.get("mode", "postpone") not in ("postpone", "none"):
            self.error("updates.mode", "must be postpone or none")
        freeze = value.get("freeze", [])
        if not isinstance(freeze, list):
            self.error("updates.freeze", "must be an array")
            return
        periods: list[tuple[int, int, str]] = []
        for index, entry in enumerate(freeze):
            path = f"updates.freeze[{index}]"
            if not isinstance(entry, dict):
                self.error(path, "must be an object")
                continue
            self.known_keys(entry, {"start", "end"}, path)
            start = day_of_year(entry.get("start"))
            end = day_of_year(entry.get("end"))
            if start is None or end is None:
                self.error(path, "needs start and end as MM-DD")
                continue
            length = (end - start) % 365 + 1
            if length > FREEZE_MAX_DAYS:
                self.error(path, f"is {length} days long. The maximum is {FREEZE_MAX_DAYS} days")
            periods.append((start, end, path))
        self.freeze_gaps(periods)

    def freeze_gaps(self, periods: list[tuple[int, int, str]]) -> None:
        if len(periods) < 2:
            return
        periods = sorted(periods)
        covered: set[int] = set()
        for start, end, path in periods:
            days = {(start - 1 + offset) % 365 for offset in range((end - start) % 365 + 1)}
            if covered & days:
                self.error(path, "overlaps a different freeze period")
            covered |= days
        for index, (_, end, path) in enumerate(periods):
            next_start, _, next_path = periods[(index + 1) % len(periods)]
            gap = (next_start - end - 1) % 365
            if gap < FREEZE_MIN_GAP_DAYS:
                self.error(
                    path,
                    f"ends {gap} days before {next_path} starts. The minimum is {FREEZE_MIN_GAP_DAYS} days",
                )

    def remote_keys(self, config: dict) -> None:
        """Checks the values of the keys that the remote config can replace."""
        if "neon_apk" in config:
            self.apk_spec(config["neon_apk"], "neon_apk")
        if "dpc_apk" in config:
            self.apk_spec(config["dpc_apk"], "dpc_apk")
        if "wifi" in config:
            self.wifi(config["wifi"])
        if "updates" in config:
            self.updates(config["updates"])
        for key, (low, high) in INT_RANGES.items():
            if key in config and not (self.is_int(config[key]) and low <= config[key] <= high):
                self.error(key, f"must be an integer from {low} to {high}")
        for key in ("hide_packages", "lock_task_extra_packages"):
            if key in config:
                self.package_list(config[key], key)

    def schema(self, config: dict) -> None:
        if config.get("schema", SCHEMA) != SCHEMA or isinstance(config.get("schema"), bool):
            self.error("schema", f"must be {SCHEMA}")

    def qr_config(self, config: dict) -> None:
        self.known_keys(config, QR_ONLY_KEYS | REMOTE_KEYS | {"schema"}, "")
        self.schema(config)
        if "pin_hash" not in config:
            # The phone has no other source for the first PIN. Without it,
            # admin mode cannot be opened.
            self.error("pin_hash", "is necessary. Make it with `kioskqr.py hash-pin`")
        else:
            problem = pin_hash_problem(config["pin_hash"])
            if problem:
                self.error("pin_hash", problem)
        if "neon_package" in config and not (
            isinstance(config["neon_package"], str) and PACKAGE_NAME.fullmatch(config["neon_package"])
        ):
            self.error("neon_package", "must be a package name")
        if "neon_cert_sha256" in config:
            self.sha256(config["neon_cert_sha256"], "neon_cert_sha256")
        if "config_url" in config:
            self.https_url(config["config_url"], "config_url")
        if "config_token" in config:
            self.string(config["config_token"], "config_token")
            if "config_url" not in config:
                self.error("config_token", "has no function without config_url")
        for key in ("allow_adb", "allow_accounts", "user_wifi"):
            if key in config and not isinstance(config[key], bool):
                self.error(key, "must be true or false")
        self.remote_keys(config)

        has_remote = "config_url" in config
        if "neon_apk" in config and "neon_cert_sha256" not in config:
            self.error("neon_cert_sha256", "is necessary with neon_apk. Get it with `kioskqr.py checksum --apk neon.apk --hex`")
        if "neon_apk" not in config and config.get("allow_accounts") is not True:
            if has_remote:
                # The pin can come from the remote config. This file alone
                # cannot show if it does.
                self.warnings.append(
                    "No neon_apk in this config and allow_accounts is not true. "
                    "The remote config must then contain neon_apk."
                )
                if "neon_cert_sha256" not in config:
                    self.error(
                        "neon_cert_sha256",
                        "is necessary: without neon_apk and allow_accounts, Neon can only come from "
                        "the remote config, and the phone installs it only with this key in the QR config",
                    )
            else:
                self.error(
                    "allow_accounts",
                    "must be true in a config with no neon_apk, because the Play Store needs a Google account",
                )

    def remote_config(self, config: dict) -> None:
        for key in config:
            if key in QR_ONLY_KEYS:
                self.error(key, "is a QR-only key. The phone ignores it in the remote config")
        self.known_keys(config, QR_ONLY_KEYS | REMOTE_KEYS | {"schema"}, "")
        self.schema(config)
        self.remote_keys(config)


def day_of_year(value: object) -> int | None:
    """MM-DD to the day number in a year that is not a leap year. 02-29 counts as 02-28, as on the phone."""
    if not isinstance(value, str) or not re.fullmatch(r"\d{2}-\d{2}", value):
        return None
    month, day = int(value[:2]), int(value[3:])
    if not 1 <= month <= 12:
        return None
    limit = 29 if month == 2 else DAYS_IN_MONTH[month - 1]
    if not 1 <= day <= limit:
        return None
    day = min(day, DAYS_IN_MONTH[month - 1])
    return sum(DAYS_IN_MONTH[: month - 1]) + day


def load_json(path: Path) -> dict:
    try:
        text = path.read_text(encoding="utf-8")
    except OSError as e:
        raise ToolError(f"Cannot read {path}: {e.strerror}") from e
    try:
        config = json.loads(text)
    except json.JSONDecodeError as e:
        raise ToolError(f"{path} is not valid JSON (line {e.lineno}: {e.msg}). Comments are not permitted.") from e
    if not isinstance(config, dict):
        raise ToolError(f"{path} must contain one JSON object.")
    return config


def report(validator: Validator, path: Path) -> None:
    for warning in validator.warnings:
        print(f"Warning: {warning}", file=sys.stderr)
    if validator.errors:
        lines = "\n".join(f"  {e}" for e in validator.errors)
        raise ToolError(f"{path} is not valid:\n{lines}")


def minimal_config(config: dict) -> dict:
    """The config for the QR code: digests in one form, defaults removed, schema always present."""
    out: dict = {"schema": SCHEMA}
    for key, value in config.items():
        if key == "schema":
            continue
        if key == "neon_cert_sha256":
            value = normalize_sha256(value)
        elif key in ("neon_apk", "dpc_apk"):
            value = {
                "version_code": value["version_code"],
                "files": [{"url": f["url"], "sha256": normalize_sha256(f["sha256"])} for f in value["files"]],
            }
        elif key == "updates":
            value = {"mode": value.get("mode", "postpone"), "freeze": value.get("freeze", [])}
        if key in DEFAULTS and value == DEFAULTS[key]:
            continue
        out[key] = value
    return out


# ---- Commands ----


def cmd_hash_pin(_: argparse.Namespace) -> None:
    print(hash_pin(read_pin()))


def cmd_checksum(args: argparse.Namespace) -> None:
    if args.apk is not None:
        digest = apk_cert_sha256(args.apk)
    else:
        digest = normalize_sha256(args.cert_sha256)
        if digest is None:
            raise ToolError("--cert-sha256 must be 64 hex digits. Colons are permitted.")
    print(digest if args.hex else to_checksum(digest))


def cmd_build(args: argparse.Namespace) -> None:
    if not args.dpc_url.startswith("https://"):
        raise ToolError("--dpc-url must start with https://")
    if not CHECKSUM.fullmatch(args.checksum):
        raise ToolError("--checksum must be 43 base64url characters. Get it with `kioskqr.py checksum`.")
    app_id = args.app_id or default_app_id()
    if app_id is None:
        raise ToolError("No kioskApplicationId in gradle.properties. Give --app-id.")
    if not PACKAGE_NAME.fullmatch(app_id):
        raise ToolError("--app-id must be a package name.")
    if (args.wifi_ssid is None) != (args.wifi_password is None):
        raise ToolError("Give --wifi-ssid and --wifi-password together, or give none of them.")
    if not 1 <= args.max_bytes <= QR_ABSOLUTE_MAX_BYTES:
        raise ToolError(f"--max-bytes must be from 1 to {QR_ABSOLUTE_MAX_BYTES}, the capacity of a QR code.")

    config = load_json(args.config)
    validator = Validator()
    validator.qr_config(config)
    report(validator, args.config)

    payload: dict = {
        EXTRA + "DEVICE_ADMIN_COMPONENT_NAME": f"{app_id}/{ADMIN_RECEIVER_CLASS}",
        EXTRA + "DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION": args.dpc_url,
        EXTRA + "DEVICE_ADMIN_SIGNATURE_CHECKSUM": args.checksum,
        EXTRA + "LEAVE_ALL_SYSTEM_APPS_ENABLED": True,
    }
    if args.wifi_ssid is not None:
        # All three or none. Without them, the setup wizard asks for a network.
        payload[EXTRA + "WIFI_SSID"] = args.wifi_ssid
        payload[EXTRA + "WIFI_SECURITY_TYPE"] = "WPA"
        payload[EXTRA + "WIFI_PASSWORD"] = args.wifi_password
    # The admin extras carry only flat primitive values reliably, so the config
    # is one string and not a nested object.
    config_text = json.dumps(minimal_config(config), separators=(",", ":"), ensure_ascii=True)
    payload[EXTRA + "ADMIN_EXTRAS_BUNDLE"] = {"config": config_text}
    # ASCII only: the scanner then has no character set to guess.
    text = json.dumps(payload, separators=(",", ":"), ensure_ascii=True)
    size = len(text.encode("ascii"))
    print(f"Payload: {size} bytes (limit {args.max_bytes})")
    if size > args.max_bytes:
        raise ToolError(
            f"The payload is {size - args.max_bytes} bytes too large for a QR code that scans reliably from paper.\n"
            "Move the large keys (wifi with ca_pem, neon_apk, dpc_apk, updates) to the remote config "
            "and set config_url in this config."
        )

    import segno  # Only `build` needs it.

    try:
        low = segno.make(text, error="l", boost_error=False, micro=False)
    except segno.DataOverflowError as e:
        raise ToolError("The payload does not fit in a QR code. Use config_url.") from e
    try:
        # Level M has more error correction. Use it only if the QR code does not get larger.
        code = segno.make(text, error="m", boost_error=False, micro=False, version=low.version)
        level = "M"
    except segno.DataOverflowError:
        code, level = low, "L"
    print(f"QR code: version {code.version}, error correction {level}")

    code.save(str(args.out), scale=8, border=4)
    print(f"Wrote {args.out}")
    if args.json_out is not None:
        args.json_out.write_text(text + "\n", encoding="ascii")
        print(f"Wrote {args.json_out}")
    print("The QR code contains secrets. Keep the files and the paper in the same place as the lab binder.")


def cmd_check_remote(args: argparse.Namespace) -> None:
    config = load_json(args.config)
    validator = Validator()
    validator.remote_config(config)
    report(validator, args.config)
    print(f"{args.config}: OK")
    if "neon_apk" in config:
        print("Note: the phone installs neon_apk only if neon_cert_sha256 is in its QR config.")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Tools for the Neon Kiosk provisioning QR code.")
    commands = parser.add_subparsers(dest="command", required=True)

    p = commands.add_parser("hash-pin", help="Ask for the admin PIN two times and print pin_hash.")
    p.set_defaults(run=cmd_hash_pin)

    p = commands.add_parser("checksum", help="Print the SHA-256 of a signing certificate.")
    source = p.add_mutually_exclusive_group(required=True)
    source.add_argument("--apk", type=Path, help="Read the certificate from this APK with apksigner.")
    source.add_argument("--cert-sha256", help="Convert this hex digest. Colons are permitted.")
    p.add_argument("--hex", action="store_true", help="Print hex (for neon_cert_sha256), not base64url.")
    p.set_defaults(run=cmd_checksum)

    p = commands.add_parser("build", help="Check a QR config and write the provisioning QR code.")
    p.add_argument("--config", type=Path, required=True, help="The QR config file (JSON).")
    p.add_argument("--dpc-url", required=True, help="The stable URL of the latest released DPC APK.")
    p.add_argument("--checksum", required=True, help="The output of `checksum` for the DPC APK.")
    p.add_argument(
        "--app-id",
        help="The applicationId of the DPC. Default: kioskApplicationId in gradle.properties.",
    )
    p.add_argument("--wifi-ssid", help="Wi-Fi network for the setup wizard. Needs --wifi-password.")
    p.add_argument("--wifi-password", help="The WPA password for --wifi-ssid.")
    p.add_argument("--max-bytes", type=int, default=DEFAULT_MAX_BYTES, help=f"Payload limit. Default: {DEFAULT_MAX_BYTES}.")
    p.add_argument("--out", type=Path, default=Path("qr.png"), help="The QR code image (PNG). Default: qr.png.")
    p.add_argument("--json-out", type=Path, help="Also write the payload JSON to this file.")
    p.set_defaults(run=cmd_build)

    p = commands.add_parser("check-remote", help="Check a remote config file.")
    p.add_argument("--config", type=Path, required=True, help="The remote config file (JSON).")
    p.set_defaults(run=cmd_check_remote)

    args = parser.parse_args(argv)
    try:
        args.run(args)
    except ToolError as e:
        print(f"Error: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
