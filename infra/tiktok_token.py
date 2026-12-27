"""Refresh a seller token in its host-side credential file before it expires (Linux/macOS)."""
import argparse
import fcntl
import json
import os
import stat
import tempfile
import time
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, Request, build_opener


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *_):
        return None


def fetch_token(account):
    query = urlencode({"app_key": account["appKey"], "app_secret": account["appSecret"],
                       "refresh_token": account["refreshToken"], "grant_type": "refresh_token"})
    request = Request("https://auth.tiktok-shops.com/api/v2/token/refresh?" + query)
    try:
        with build_opener(NoRedirect()).open(request, timeout=15) as response:
            reply = json.loads(response.read(65537))
    except HTTPError as exc:
        raise ValueError(f"授权服务返回 HTTP {exc.code}") from None
    except (URLError, OSError, ValueError):
        raise ValueError("授权服务不可用或返回格式无效") from None
    if not isinstance(reply, dict) or reply.get("code") != 0 or not isinstance(reply.get("data"), dict):
        raise ValueError("卖家令牌续期未获授权，请核对授权状态")
    return reply["data"]


def refresh(path):
    path = path.resolve(strict=True)
    # Lock a stable sibling: replacing the token file also replaces its inode.
    with os.fdopen(os.open(str(path) + ".lock", os.O_RDWR | os.O_CREAT, 0o600), "r+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        with path.open() as source:
            info = os.fstat(source.fileno())
            account = json.load(source)
        now = int(time.time())
        if not isinstance(account, dict) or not all(isinstance(account.get(k), str) and account[k]
                for k in ("shopId", "appKey", "appSecret", "refreshToken")):
            raise ValueError("卖家授权文件缺少店铺、应用或刷新令牌")
        if account.get("accessToken") and int(account.get("accessTokenExpiresAt", 0)) > now + 7200:
            return False
        # Prepare replacement and verify file ownership before requesting new credentials.
        fd, name = tempfile.mkstemp(dir=path.parent)
        try:
            with os.fdopen(fd, "w") as target:
                dest = os.fstat(target.fileno())
                if (dest.st_uid, dest.st_gid) != (info.st_uid, info.st_gid):
                    os.fchown(target.fileno(), info.st_uid, info.st_gid)
                os.fchmod(target.fileno(), stat.S_IMODE(info.st_mode))
                data = fetch_token(account)
                if not all(isinstance(data.get(k), str) and data[k] for k in ("access_token", "refresh_token")):
                    raise ValueError("授权服务未返回完整令牌")
                expires = int(data.get("access_token_expire_in") or 0)
                if expires <= now:
                    raise ValueError("授权服务返回的有效期无效")
                account.update(accessToken=data["access_token"], accessTokenExpiresAt=expires,
                               refreshToken=data["refresh_token"])
                json.dump(account, target, ensure_ascii=False, indent=2)
                target.write("\n")
                target.flush()
                os.fsync(target.fileno())
            os.replace(name, path)
        finally:
            Path(name).unlink(missing_ok=True)
        return True


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("account", type=Path, help="当前店铺的授权 JSON 文件路径")
    args = parser.parse_args()
    try:
        print("卖家授权文件已更新" if refresh(args.account) else "卖家令牌仍在有效期内")
    except (OSError, ValueError, TypeError):
        parser.exit(1, "卖家授权续期失败，原文件已保留。请检查店铺授权、服务状态与文件权限。\n")
