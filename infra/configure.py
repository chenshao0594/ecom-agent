"""Add missing local pilot secrets without rotating existing credentials."""
from pathlib import Path
import os
import secrets

path = Path(__file__).resolve().parents[1] / ".env"
keys = ("MYSQL_ROOT_PASSWORD", "DATABASE_PASSWORD", "MIGRATION_PASSWORD", "REDIS_PASSWORD",
        "AGENT_KEY", "COMPUTER_KEY", "DEMO_PASSWORD")
with os.fdopen(os.open(path, os.O_RDWR | os.O_CREAT | os.O_APPEND, 0o600), "a+") as out:
    out.seek(0)
    original = out.read()
    present = {line.split("=", 1)[0].strip() for line in original.splitlines() if "=" in line}
    missing = [key for key in keys if key not in present]
    if missing and original and not original.endswith("\n"):
        out.write("\n")
    for key in missing:
        out.write(f"{key}={secrets.token_urlsafe(32)}\n")
print("本地配置就绪，演示账号密码见 .env 的 DEMO_PASSWORD")
