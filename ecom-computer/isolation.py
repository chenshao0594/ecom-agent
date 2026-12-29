"""Each browser gets its own scratch space and only the environment it needs."""
import os
from collections import Counter


def sandbox_enabled():
    value = os.getenv("CHROMIUM_SANDBOX", "false").lower()
    if value not in {"true", "false"}:
        raise ValueError("CHROMIUM_SANDBOX must be true or false")
    return value == "true"


def environment(home, display=None):
    env = {"PATH": os.environ["PATH"], "LANG": "C.UTF-8", "HOME": home, "TMPDIR": home,
           "XDG_RUNTIME_DIR": home, "XDG_CACHE_HOME": home + "/cache", "XDG_CONFIG_HOME": home + "/config"}
    if display:
        env.update(DISPLAY=display, XAUTHORITY=home + "/.Xauthority")
    return env


def saturated(research, desks):
    """Keep two of four slots available to other tenants, across both browser types."""
    counts = Counter(session.ref.tenant for session in research.values())
    counts.update(desk.job["tenant"] for desk in desks.values())
    return sorted(tenant for tenant, count in counts.items() if count >= 2)
