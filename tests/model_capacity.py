"""Change and restore the model concurrency limits on an isolated Compose demo only."""
import os
from urllib.parse import urlparse

from playwright.sync_api import expect, sync_playwright
from pilot import BASE, User, setting
from workspace_ui import sign_in

url = urlparse(BASE)
if url.hostname not in {"localhost", "127.0.0.1"} or url.port in {None, 8780} or not setting("DEMO_PASSWORD"):
    raise RuntimeError("请使用独立的本机演示项目，指定非 8780 端口的 PILOT_URL")

password = setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD")
platform = User("platform", password)
member = User("admin", setting("DEMO_PASSWORD"), tenant="voyage")
path = "/api/platform/usage/capacity"
member.call("GET", path, status=403)
current = platform.call("GET", path)
assert not current["tenants"], "请在没有活跃模型调用的独立验收环境运行"
before = current["history"][0]
revision = before["revision"]
total = before["global_limit"] + (1 if before["global_limit"] < 64 else -1)
limit = min(before["tenant_limit"], total)
form = {"revision":revision,"globalLimit":total,"tenantLimit":limit}
member.call("PUT", path, json=form, status=403)
platform.call("PUT", path, json={**form, "tenantLimit":total+1}, status=400)

try:
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        page = browser.new_page(viewport={"width":390,"height":844})
        page.goto(BASE+"/platform")
        sign_in(page, "platform", password)
        page.get_by_role("button",name="资源用量").click()
        area = page.get_by_role("region", name="模型并发")
        area.get_by_text(f"调整模型并发 · v{revision}", exact=True).click()
        area.get_by_label("全局名额").fill(str(total))
        area.get_by_label("单企业名额").fill(str(limit))
        page.once("dialog", lambda dialog: dialog.accept())
        area.get_by_role("button",name="保存并发上限").click()
        expect(area).to_contain_text(f"调整模型并发 · v{revision+1}")
        expect(area).to_contain_text(f"占用 0 / {total}")
        assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
        platform.call("PUT", path, json=form, status=409)
        browser.close()
finally:
    latest = platform.call("GET", path)["history"][0]
    if (latest["revision"], latest["global_limit"], latest["tenant_limit"]) == (revision+1,total,limit):
        platform.call("PUT", path, json={"revision":revision+1,"globalLimit":before["global_limit"],
                                       "tenantLimit":before["tenant_limit"]})
history = platform.call("GET", path)["history"]
assert history[1]["replaced_at"] and history[2]["replaced_at"] and not history[0].get("replaced_at")
restored = history[0]
assert restored["revision"] == revision+2
assert (restored["global_limit"],restored["tenant_limit"]) == (before["global_limit"],before["tenant_limit"])
print("并发上限权限隔离、移动端发布、过期版本拒绝、历史保留与恢复原值通过")
