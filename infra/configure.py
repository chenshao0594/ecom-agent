"""Prepare local credentials without rotating infrastructure secrets."""
import argparse
import os
import secrets
import tempfile
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("--simple-demo-login", action="store_true", help="将已启用的本机演示登录切换为 admin0594")
args = parser.parse_args()
root = Path(__file__).resolve().parents[1]
path = root / ".env"
original = path.read_text() if path.exists() else ""
lines = original.splitlines()
present = {k.strip(): v.strip() for k, v in (line.split("=", 1) for line in lines if "=" in line and not line.startswith("#"))}
for key in ("MYSQL_ROOT_PASSWORD", "DATABASE_PASSWORD", "MIGRATION_PASSWORD", "REDIS_PASSWORD",
            "AGENT_KEY", "COMPUTER_KEY", "SELLER_DESKTOP_KEY", "SELLER_PRIVATE_KEY", "OPS_DEMO_SECRET", "TIKTOK_DEMO_SECRET", "DEMO_PASSWORD"):
    if key not in present:
        value = secrets.token_urlsafe(32)
        if key == "DEMO_PASSWORD":
            value = "" if os.environ.get("PLATFORM_PASSWORD") or present.get("PLATFORM_PASSWORD") else "admin0594"
        lines.append(f"{key}={value}")
if args.simple_demo_login:
    lines = ["DEMO_PASSWORD=admin0594" if line.startswith("DEMO_PASSWORD=") and line.split("=", 1)[1] else line
             for line in lines]
updated = "\n".join(lines) + "\n"
if updated != original:
    with tempfile.NamedTemporaryFile(mode="w", dir=root, delete=False) as out:
        out.write(updated)
    os.replace(out.name, path)
(root / ".local/tiktok").mkdir(parents=True, exist_ok=True)
(root / ".local/operations").mkdir(parents=True, exist_ok=True)
print("本机环境配置就绪")
