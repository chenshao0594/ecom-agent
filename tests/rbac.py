"""Tenant RBAC acceptance on the real API and two independent Chromium profiles."""
import os
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright
from pilot import BASE, PASSWORD, SUFFIX, User, provision, setting
from workspace_ui import sign_in

SYSTEM = "/admin-api/system"


def button(area, name):
    return area.get_by_role("button", name=name, exact=True)


def enter(page, tenant, name):
    page.goto(BASE)
    sign_in(page, name, PASSWORD, tenant)
    expect(page.get_by_role("heading", name="运营工作台", exact=True)).to_be_visible()


def save(dialog, title="保存"):
    button(dialog, title).click()
    expect(dialog).not_to_be_visible()


def platform_menu(page, admin):
    """Create a button in the platform catalog and check its enterprise availability."""
    page.goto(BASE + "/platform")
    sign_in(page, "platform", setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD"))
    button(page, "菜单管理").click()
    button(page, "新增菜单").click()
    dialog = page.get_by_role("dialog")
    title, code = "选品核验-" + SUFFIX, "ecom:task:inspect-" + SUFFIX
    dialog.get_by_label("菜单名称").fill(title)
    dialog.get_by_label("菜单类型").select_option("3")
    dialog.get_by_label("上级菜单").select_option("20")
    dialog.get_by_label("权限标识").fill(code)
    save(dialog)
    row = page.get_by_role("row").filter(has_text=title)
    expect(row).to_be_visible()
    assert any(m["permission"] == code for m in admin.system("GET", "/menu/simple-list"))
    button(row, "编辑").click()
    dialog.get_by_role("combobox", name="状态").select_option("1")
    save(dialog)
    expect(row.get_by_text("停用", exact=True)).to_be_visible()
    assert not any(m["permission"] == code for m in admin.system("GET", "/menu/simple-list"))
    button(row, "删除").click()
    save(dialog, "确认")
    expect(row).to_have_count(0)


def main():
    platform = User("platform", setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD"))
    admin, tenant = provision(platform, "qa-rbac")
    other, _ = provision(platform, "qa-other")
    restricted = "staff-" + SUFFIX
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        page = browser.new_page(locale="zh-CN", viewport={"width": 1360, "height": 900})
        page.set_default_timeout(7000)
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        enter(page, tenant, tenant)
        dialog = page.get_by_role("dialog")
        page.get_by_role("link", name="部门管理").click()
        button(page, "新增部门").click()
        dialog.get_by_label("部门名称").fill("选品一组")
        dialog.get_by_label("默认数据范围").select_option("5")
        save(dialog)
        expect(page.get_by_role("row").filter(has_text="选品一组")).to_be_visible()
        page.get_by_role("link", name="角色管理").click()
        button(page, "新增角色").click()
        dialog.get_by_label("角色名称").fill("选品专员")
        dialog.get_by_label("角色标识").fill("specialist")
        save(dialog)
        role = page.get_by_role("row").filter(has_text="选品专员")
        button(role, "菜单权限").click()
        for name in ("运营工作台", "任务中心", "企业资料", "下载原件"):
            dialog.get_by_role("checkbox", name=name, exact=True).check()
        save(dialog, "保存授权")
        button(role, "数据权限").click()
        dialog.get_by_label("商品档案（按来源任务）").select_option("4")
        save(dialog, "保存授权")
        rid = admin.system("GET", "/role/page", params={"code": "specialist"})["list"][0]["id"]
        assert admin.system("GET", "/permission/doc-scopes", params={"roleId": rid}) == [
            {"resourceCode": "product", "dataScope": 4}]
        other.call("POST", SYSTEM + "/permission/assign-role-menu", status=404, json={"roleId": rid, "menuIds": []})
        page.get_by_role("link", name="用户管理").click()
        button(page, "新增用户").click()
        dialog.get_by_label("登录账号").fill(restricted)
        dialog.get_by_label("用户姓名").fill("小陈")
        dialog.get_by_label("初始密码").fill(PASSWORD)
        dialog.get_by_label("所属部门").select_option(label="选品一组")
        dialog.get_by_role("checkbox", name="选品专员").check()
        dialog.get_by_role("checkbox", name="美国站").check()
        save(dialog)
        staff_row = page.get_by_role("row").filter(has_text=restricted)
        expect(staff_row).to_contain_text("选品专员")
        page.set_viewport_size({"width": 390, "height": 844})
        assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth + 1")
        page.set_viewport_size({"width": 1360, "height": 900})
        with page.expect_download() as sheet:
            button(page, "导出").click()
        assert sheet.value.path().read_bytes()[:2] == b"PK"

        app = User(restricted, PASSWORD, tenant=tenant)
        app.base = admin.base
        grants = app.system("GET", "/auth/get-permission-info")
        assert grants["roles"] == ["specialist"]
        assert "ecom:task:query" in grants["permissions"] and "ecom:task:create" not in grants["permissions"]
        app.call("GET", SYSTEM + "/user/page", status=403)
        app.api("POST", "/tasks", json={"requestId": str(uuid4()), "goal": "调研", "shop": "us", "wanted": 1}, status=403)
        hidden = admin.task(goal="仅管理员创建的选品任务")["id"]
        source = admin.upload("QUOTE", "quotes.csv")["id"]
        app.api("GET", "/materials/" + source + "/file", status=404)
        app.api("GET", "/tasks/" + hidden, status=404)
        assert app.api("GET", "/overview")["tasks"] == []

        user_page = browser.new_page(locale="zh-CN")
        user_page.on("pageerror", lambda e: errors.append(str(e)))
        enter(user_page, tenant, restricted)
        expect(user_page.get_by_role("link", name="角色管理")).to_have_count(0)
        expect(button(user_page, "创建任务")).to_have_count(0)
        page.get_by_role("link", name="角色管理").click()
        button(role, "菜单权限").click()
        dialog.get_by_role("checkbox", name="创建任务", exact=True).check()
        save(dialog, "保存授权")
        user_page.evaluate("window.dispatchEvent(new Event('focus'))")
        expect(button(user_page, "创建任务")).to_be_visible()
        hidden_link = user_page.get_by_role("link", name="仅管理员创建的选品任务")
        expect(hidden_link).to_have_count(0)
        own = app.task()["id"]
        assert [t["id"] for t in app.api("GET", "/overview")["tasks"]] == [own]
        button(role, "数据权限").click()
        dialog.get_by_label("选品任务").select_option("1")
        save(dialog, "保存授权")
        assert {t["id"] for t in app.api("GET", "/overview")["tasks"]} == {own, hidden}
        app.api("GET", "/tasks/" + hidden)
        user_page.evaluate("window.dispatchEvent(new Event('focus'))")
        expect(hidden_link).to_be_visible()
        admin.api("PUT", "/members/" + restricted + "/shops", json={"shops": []})
        app.api("GET", "/tasks/" + hidden, status=404)
        user_page.evaluate("window.dispatchEvent(new Event('focus'))")
        expect(user_page.get_by_text("尚未分配可访问的店铺", exact=False)).to_be_visible()
        admin.api("PUT", "/members/" + restricted + "/shops", json={"shops": ["us"]})
        app.api("GET", "/materials/" + source + "/file", status=404)
        button(role, "编辑").click()
        dialog.get_by_role("combobox", name="状态").select_option("1")
        save(dialog)
        assert not app.system("GET", "/auth/get-permission-info")["permissions"]
        app.api("GET", "/tasks/" + own, status=403)
        app.api("GET", "/overview", status=403)
        user_page.evaluate("window.dispatchEvent(new Event('focus'))")
        expect(user_page.get_by_text("当前账号未获得该页面权限", exact=False)).to_be_visible()
        # A disabled grant remains visible to its administrator and can be removed explicitly.
        page.get_by_role("link", name="用户管理").click()
        button(staff_row, "分配角色").click()
        archived = dialog.get_by_role("checkbox", name="选品专员", exact=False)
        expect(archived).to_be_checked()
        expect(dialog).to_contain_text("已停用")
        save(dialog, "确认")
        button(staff_row, "分配角色").click()
        archived.uncheck()
        save(dialog, "确认")
        expect(staff_row).not_to_contain_text("选品专员")
        # An old dialog cannot overwrite a subsequent removal or reassign a disabled role.
        target = {"userId": grants["user"]["id"], "roleIds": [rid]}
        for expected, status in [([rid], 409), ([], 400)]:
            admin.call("POST", SYSTEM + "/permission/assign-user-role", status=status,
                       json={**target, "expectedRoleIds": expected})
        assert admin.system("GET", "/permission/list-user-roles", params={"userId": target["userId"]}) == []
        platform_menu(page, admin)
        assert not errors, errors
        user_page.context.close()
        page.context.close()
        browser.close()
    print("通过部门、用户、角色、菜单、按钮、单据权限、分配店铺、导出、跨企业拒绝及同一令牌实时撤权")


if __name__ == "__main__":
    main()
