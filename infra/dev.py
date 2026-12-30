"""Run the built Java service, both Python services and Vite against the dev database."""
import os
import signal
import subprocess
import sys
import time
from pathlib import Path

root = Path(__file__).resolve().parents[1]
config = dict(line.split("=", 1) for line in (root / ".env").read_text().splitlines() if line and not line.startswith("#"))
config.update(os.environ)
common = {k: config[k] for k in ("PATH", "HOME", "TMPDIR", "LANG", "LC_ALL", "JAVA_HOME", "SYSTEMROOT") if k in config}
server = "http://127.0.0.1:18780"
computer = "http://127.0.0.1:18102"
agent = "http://127.0.0.1:18101"
uvicorn = str(root / ".venv/bin/uvicorn")
java = str(Path(config["JAVA_HOME"]) / "bin/java") if config.get("JAVA_HOME") else "java"
processes = []


def start(cmd, cwd, keys=(), **settings):
    env = {**common, **{k: config[k] for k in keys if k in config}, **settings}
    processes.append(subprocess.Popen(cmd, cwd=root / cwd, env=env))


def stop(*_):
    for p in reversed(processes):
        if p.poll() is None:
            p.terminate()


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, stop)
    try:
        demo_secret = config.get("TIKTOK_DEMO_SECRET", "") if config.get("DEMO_PASSWORD") else ""
        if demo_secret:
            start([sys.executable, "server.py"], "infra/tiktok-demo", TIKTOK_DEMO_SECRET=demo_secret,
                  DEMO_LISTEN="127.0.0.1", DEMO_PORT="18090", DEMO_STATE_DIR=str(root / ".local/demo-receiver"))
        ops = config.get("OPS_DEMO_SECRET", "") if config.get("DEMO_PASSWORD") else ""
        if ops:
            start([sys.executable, "receiver.py"], "infra/ops-demo", OPS_DEMO_SECRET=ops,
                  OPS_LOCAL_DEMO="true", OPS_STATE_DIR=str(root / ".local/operations-demo"))
        start([java, "-jar", "target/ecom-server-0.1.0.jar"], "ecom-server",
              ("DATABASE_PASSWORD","REDIS_PASSWORD","MIGRATION_PASSWORD","DEMO_PASSWORD","PLATFORM_PASSWORD","AGENT_KEY","COMPUTER_KEY","SELLER_DESKTOP_KEY","RESEARCH_SOURCE","OPENAI_MODEL"),
              DATABASE_URL="jdbc:mysql://127.0.0.1:" + config.get("DB_DEV_PORT","53306") + "/ecom?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&sslMode=DISABLED",
              REDIS_PORT=config.get("REDIS_DEV_PORT","56379"),
              MODEL_BILLING_DIR=str(root / config.get("MODEL_BILLING_DIR",".local/billing")),
              TIKTOK_ACCOUNTS_DIR=str(root / config.get("TIKTOK_ACCOUNTS_DIR",".local/tiktok")),
              OPS_CONFIG_DIR=str(root / config.get("OPS_CONFIG_DIR",".local/operations")),
              OPS_LOCAL_DEMO="true", OPS_DEMO_SECRET=ops, SELLER_DESKTOP_URL="http://127.0.0.1:18103",
              TIKTOK_DEMO_URL="http://127.0.0.1:18090", TIKTOK_DEMO_SECRET=demo_secret,
              SERVER_PORT="18780", SERVER_ADDRESS="127.0.0.1", AGENT_URL=agent)
        start([uvicorn,"main:app","--host","127.0.0.1","--port","18101","--no-access-log"], "ecom-agent",
              ("AGENT_KEY","OPENAI_MODEL"), MODEL_KEYS_DIR=str(root / config.get("MODEL_KEYS_DIR",".local/inference")), SERVER_URL=server, COMPUTER_URL=computer)
        start([uvicorn,"main:app","--host","127.0.0.1","--port","18102","--no-access-log"], "ecom-computer",
              ("COMPUTER_KEY","CHROMIUM_EXECUTABLE","CATALOG_DIR","CHROMIUM_SANDBOX"), SERVER_URL=server, BROWSER_ROLE="research")
        start([uvicorn,"main:app","--host","127.0.0.1","--port","18103","--no-access-log"], "ecom-computer",
              ("SELLER_DESKTOP_KEY","CHROMIUM_SANDBOX"), SERVER_URL=server, BROWSER_ROLE="seller")
        start(["node","node_modules/vite/bin/vite.js","--host","127.0.0.1"],"web")
        while all(p.poll() is None for p in processes):
            time.sleep(0.5)
    except KeyboardInterrupt:
        pass
    finally:
        stop()
        for p in processes:
            p.wait()
