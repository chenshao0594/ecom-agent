"""MySQL + ops-demo acceptance. Use fresh workspaces and in-memory synthetic CSVs only."""
import os

from playwright.sync_api import expect, sync_playwright

from pilot import BASE, PASSWORD, SUFFIX, User, provision, setting
from workspace_ui import sign_in


def evidence(count):
    # Stay inside the EVIDENCE limits (500 rows, 1200 characters per field).
    header = "sku,spec,market,source,collected_on,sample,demand,competitor,complaint\r\n"
    notes = ",".join(("需要分层收纳" * 80, "同类配有挂钩" * 75, "拉链不够顺滑" * 65))
    rows = (f"QA-{i},M,US,合成样本{i},2026-01-10,32,{notes}\r\n" for i in range(count))
    return (header + "".join(rows)).encode("utf-8")


def member(owner, tenant, role, shop):
    name = f"archive-{role.lower()}-{SUFFIX}"
    owner.api("POST", "/members", json={"login": name, "password": PASSWORD, "role": role, "shopIds": [shop]})
    user = User(name, PASSWORD, tenant=tenant)
    user.base = owner.base
    return user


def exercise_api(owner, tenant, other):
    assert owner.api("GET", "/overview")["archiveEnabled"], "演示环境未启用原件归档"
    owner.api("POST", "/shops", json={"id": "uk", "name": "英国站", "market": "GB", "timeZone": "Europe/London"})
    limited = member(owner, tenant, "OPERATOR", "uk")
    viewer = member(owner, tenant, "VIEWER", "us")
    assert not viewer.api("GET", "/overview")["archiveEnabled"]
    body = evidence(320)
    assert 1024**2 < len(body) < 4 * 1024**2

    def upload():
        return owner.api("POST", "/materials", data={"shop": "us", "kind": "EVIDENCE"},
                         files={"file": ("large-archive.csv", body, "text/csv")})

    imported = upload()
    assert imported["count"] == 320 and not imported["duplicate"] and imported.get("archived"), imported
    identifier = imported["id"]
    path = "/materials/" + identifier
    assert upload() == {"id": identifier, "count": 320, "duplicate": True}

    def check(version, archived):
        matches = [row for row in owner.api("GET", "/overview")["materials"] if row["id"] == identifier]
        assert len(matches) == 1
        row = matches[0]
        assert row["archive_version"] == version and row["archived"] == int(archived), row
        assert row["verified_at"] and not row["archive_pending"] and row["count"] == 320
        assert not {"raw_file", "archive_store", "digest"}.intersection(row)
        response = owner.api("GET", path + "/file")
        assert "no-store" in response.headers["cache-control"] and response.content == body

    check(1, True)
    for forbidden in (other, limited):
        assert all(row["id"] != identifier for row in forbidden.api("GET", "/overview")["materials"])
        forbidden.api("GET", path + "/file", status=404)
        forbidden.api("POST", path + "/restore?version=1", status=404)
    other.call("GET", owner.base + path + "/file", status=403)
    assert viewer.api("GET", path + "/file").content == body
    for action in ("archive", "verify", "restore"):
        viewer.api("POST", path + "/" + action + "?version=1", status=403)
    owner.api("POST", path + "/archive?version=1", status=409)
    owner.api("POST", path + "/verify?version=1")
    owner.api("POST", path + "/restore?version=1", status=409)
    check(2, True)
    owner.api("POST", path + "/restore?version=2")
    owner.api("POST", path + "/restore?version=3", status=409)
    owner.api("POST", path + "/verify?version=3", status=409)
    check(3, False)
    # The immutable backup already exists. Re-archiving must read it back before switching.
    owner.api("POST", path + "/archive?version=3")
    check(4, True)


def exercise_ui(tenant):
    name, body = "archive-ui.csv", evidence(1)
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        page = browser.new_page(viewport={"width": 1360, "height": 900}, locale="zh-CN")
        errors = []
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.goto(BASE)
        sign_in(page, tenant, PASSWORD)
        page.get_by_role("link", name="企业资料", exact=True).click()
        page.get_by_label("资料类型").select_option("EVIDENCE")
        page.get_by_label("CSV 或 XLSX · 上限 4 MB").set_input_files(
            {"name": name, "mimeType": "text/csv", "buffer": body})
        row = page.locator(".record").filter(has=page.get_by_text(name, exact=True))

        def move(scope, button, version, location):
            with page.expect_response(lambda r: r.url.endswith(f"/api/w/{tenant}/overview")) as updated:
                scope.get_by_role("button", name=button, exact=True).click()
            records = [item for item in updated.value.json()["materials"] if item["filename"] == name]
            assert len(records) == 1 and records[0]["archive_version"] == version, records
            assert not records[0]["archive_pending"]
            expect(row).to_contain_text(location)
            with page.expect_download() as saved:
                row.get_by_role("link", name="下载原件", exact=True).click()
            assert saved.value.suggested_filename == name and saved.value.path().read_bytes() == body

        move(page, "导入文件", 0, "数据库")
        move(row, "归档原件", 1, "对象存储")
        expect(row).to_contain_text("上次核验")
        move(row, "校验原件", 2, "对象存储")
        expect(page.get_by_text(name + " · 原件摘要校验通过", exact=True)).to_be_visible()
        dialogs = []

        def confirm(dialog):
            dialogs.append(dialog.message)
            if len(dialogs) == 1:
                dialog.dismiss()
            else:
                dialog.accept()

        page.on("dialog", confirm)
        row.get_by_role("button", name="回迁原件", exact=True).click()
        expect(row).to_contain_text("对象存储")
        move(row, "回迁原件", 3, "数据库")
        assert len(dialogs) == 2 and all("MySQL" in prompt and "备份会保留" in prompt for prompt in dialogs)
        page.reload()
        expect(row.get_by_role("button", name="归档原件", exact=True)).to_be_visible()
        expect(row).to_contain_text("数据库")
        assert not errors, errors
        browser.close()


if __name__ == "__main__":
    platform = User("platform", setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD"))
    owner, tenant = provision(platform, "qa-archive")
    other, ui_tenant = provision(platform, "qa-archive-ui")
    exercise_api(owner, tenant, other)
    exercise_ui(ui_tenant)
    print("通过大文件自动归档、跨企业及店铺隔离、只读权限、版本冲突、原件校验和浏览器回迁")
