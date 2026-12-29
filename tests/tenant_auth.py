"""Exercise the MES-style login contract against MySQL/Redis and real Chromium."""
import os
from secrets import token_urlsafe

from playwright.sync_api import expect, sync_playwright

from pilot import BASE, PASSWORD, SUFFIX, User, setting, subscription
from workspace_ui import sign_in


def main():
    platform = User("platform", setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD"))
    companies = []
    for tag, password in (("red", PASSWORD), ("blue", token_urlsafe(20))):
        workspace = f"qa-{tag}-{SUFFIX}"
        login_name = "login-" + workspace
        website = workspace + ".example"
        platform.call("POST", "/api/platform/workspaces", json={
            "id": workspace,
            "subscription": subscription(workspace, loginName=login_name, website=website),
            "admin": {"login": "admin", "password": password, "role": "ADMIN"},
        })
        tenant = platform.system("GET", "/tenant/get-by-website", params={"website": website.upper()})
        assert tenant["loginName"] == login_name
        app = User("admin", password, tenant=" " + login_name.upper() + " ")
        assert app.tenant_id == tenant["id"]
        assert app.system("GET", "/auth/get-permission-info")["workspace"]["id"] == workspace
        companies.append((workspace, login_name, app))
    (red, login, first), (blue, _, second) = companies
    assert first.tenant_id != second.tenant_id
    info = "/admin-api/system/auth/get-permission-info"
    for header in ("tenant-id", "visit-tenant-id"):
        first.call("GET", info, headers={header: str(second.tenant_id)}, status=403)
    first.call("GET", "/api/w/" + blue + "/overview", status=403)
    platform.call("GET", "/api/w/" + red + "/overview", status=403)
    assert first.system("GET", "/auth/get-permission-info")["user"]["username"] == "admin"

    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        page = browser.new_page()
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.goto(BASE)
        sign_in(page, "admin", PASSWORD, login)
        home = page.get_by_role("heading", name="运营工作台", exact=True)
        expect(home).to_be_visible()
        assert f"#/{red}/" in page.url
        # Force one 401 at the browser boundary. All subsequent calls hit the real server.
        page.route("**" + info, lambda route: route.fulfill(status=401, json={"code": 401}), times=1)
        with page.expect_response("**/auth/refresh-token") as refresh:
            page.reload()
        assert refresh.value.json()["code"] == 0
        expect(home).to_be_visible()
        web = User("admin", PASSWORD, tenant=login, client_type=1)
        page.reload()
        expect(page.get_by_role("alert")).to_contain_text("其他设备登录")
        expect(page.get_by_label("企业简称", exact=True)).to_have_value(login)
        assert first.system("GET", "/auth/get-permission-info")["workspace"]["id"] == red
        sign_in(page, "admin", PASSWORD, login)
        expect(home).to_be_visible()
        web.call("GET", info, status=401)
        page.get_by_role("link", name="企业设置").click()
        expect(page.get_by_role("heading", name="登录日志")).to_be_visible()
        updated = token_urlsafe(20)
        for label, value in (("当前密码", PASSWORD), ("新密码", updated), ("确认新密码", updated)):
            page.get_by_label(label, exact=True).fill(value)
        page.get_by_role("button", name="修改密码", exact=True).click()
        expect(page.get_by_role("alert")).to_contain_text("密码已修改")
        first.call("GET", info, status=401)
        assert second.system("GET", "/auth/get-permission-info")["workspace"]["id"] == blue
        sign_in(page, "admin", updated, login)
        # Reauthentication restores the page within the same enterprise.
        expect(page.get_by_role("heading", name="账号安全")).to_be_visible()
        page.get_by_role("button", name="切换企业").click()
        expect(page.get_by_label("企业简称", exact=True)).to_have_value("")
        sign_in(page,"admin",updated,login)
        expect(home).to_be_visible()
        page.route("**/auth/get-permission-info", lambda route:route.fulfill(status=403,json={"code":403,"msg":"企业已过期"}))
        page.evaluate("window.dispatchEvent(new Event('focus'))")
        expect(page.get_by_role("button",name="登录",exact=True)).to_be_visible()
        assert page.evaluate("sessionStorage.getItem('ecom.workspace')") is None
        assert not errors, errors
        page.context.close()
        browser.close()
    print("通过同名账号隔离、域名和简称解析、跨租户拒绝、401 续期、Web 互斥、App 共存、密码撤销和切换企业")


if __name__ == "__main__":
    main()
