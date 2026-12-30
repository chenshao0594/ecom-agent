"""Create a local Compose overlay for the full set of dedicated seller desktops."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
from tempfile import NamedTemporaryFile


def slot_for(tenant):
    return hashlib.sha256(tenant.lower().encode()).hexdigest()[:16]


def generate(root, tenants):
    names = sorted(t.lower() for t in tenants)
    if (not names or len(set(names)) != len(names)
            or any(not re.fullmatch("[a-zA-Z0-9_-]{1,64}", t) for t in tenants)):
        raise ValueError("请指定不重复的企业编号，仅允许 1 至 64 位字母、数字、下划线和短横线")
    local = root / ".local"
    local.mkdir(exist_ok=True)
    output = local / "desktops.json"
    previous = json.loads(output.read_text())["services"] if output.exists() else {}
    bindings, internal, networks, services = [], [], {}, {}
    for name in names:
        slot = slot_for(name)
        server = "seller-private-" + slot
        if server in services:
            raise ValueError("企业路由重复")
        env = previous.get(server, {}).get("environment", {})
        if env and env["SELLER_PRIVATE_WORKSPACE"] != name:
            raise ValueError("桌面已有其他绑定")
        key = env.get("SELLER_DESKTOP_KEY", secrets.token_urlsafe(32))
        if not re.fullmatch("[a-zA-Z0-9_-]{24,128}", key):
            raise ValueError("请检查已有专用服务密钥")
        bindings.append(f"{slot}:{name}:{key}")
        entry, sources = "desk-" + slot, "sources-" + slot
        internal.append(entry)
        networks[entry] = {"internal": True}
        networks[sources] = {}
        services[server] = {
            "build": "./ecom-computer", "init": True, "read_only": True,
            "tmpfs": ["/tmp", "/home/pwuser/.cache", "/home/pwuser/.config"],
            "shm_size": "256mb", "security_opt": ["no-new-privileges:true"],
            "environment": {"SERVER_URL": "http://server:8080", "BROWSER_ROLE": "seller",
                            "SELLER_DESKTOP_KEY": key, "SELLER_PRIVATE_WORKSPACE": name,
                            "SELLER_DESKTOP_SLOT": slot, "CHROMIUM_SANDBOX": "${CHROMIUM_SANDBOX:-false}"},
            "networks": [entry, sources],
            "healthcheck": {"test": ["CMD", "python", "-c",
                             "from urllib.request import urlopen; urlopen('http://127.0.0.1:8102/health', timeout=2).close()"],
                            "interval": "5s", "timeout": "3s", "retries": 20}}
    services["server"] = {"networks": internal, "environment": {"SELLER_DESKTOP_ROUTES": ",".join(bindings)}}
    services["web"] = {"networks": internal}
    # The file contains credentials. Replace atomically with owner-only permissions.
    with NamedTemporaryFile(mode="w", dir=local, delete=False) as f:
        json.dump({"services": services, "networks": networks}, f, indent=2)
    os.replace(f.name, output)
    return output


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="生成专用桌面配置。每次需传入全部专用企业编号。")
    parser.add_argument("tenants", nargs="+")
    args = parser.parse_args()
    generate(Path(__file__).resolve().parents[1], args.tenants)
    print(f"已为 {len(args.tenants)} 家企业生成 .local/desktops.json，请勿分享该文件")
