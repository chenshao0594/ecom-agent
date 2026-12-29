"""Use the locally seeded shop and verify actual browser downloads."""
import os
from playwright.sync_api import expect, sync_playwright
from pilot import BASE, User, setting
from workspace_ui import sign_in


def main():
    pw = setting("DEMO_PASSWORD")
    user = User("admin", pw)
    products = user.call("GET", "/api/w/voyage/products")
    item = next(p for p in products if p["shop_id"] == "us" and p["sku"] == "TR-080")
    with sync_playwright() as client:
        browser = client.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        page = browser.new_page(viewport={"width": 390, "height": 844})
        page.goto(BASE)
        sign_in(page, "admin", pw)
        expect(page.get_by_role("heading", name="运营工作台", exact=True)).to_be_visible()
        page.goto(BASE+"/#/voyage/products/"+item["id"])
        page.get_by_text("导出宣传图与短视频", exact=False).first.click()
        page.get_by_label("短句").fill("Travel light")
        with page.expect_download() as image:
            page.get_by_role("button", name="导出宣传图", exact=True).click()
        raw = image.value.path().read_bytes()
        assert raw[:4] == b"\x89PNG" and int.from_bytes(raw[16:20]) == 720 and int.from_bytes(raw[20:24]) == 1280
        page.get_by_label("上传实拍图").set_input_files({"name":"sample.png", "mimeType":"image/png", "buffer":raw})
        with page.expect_download(timeout=18000) as clip:
            page.get_by_role("button", name="导出短视频", exact=True).click()
        video = clip.value.path().read_bytes()
        assert len(video)>10000 and video[:4] == bytes.fromhex("1a45dfa3")
        assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
        browser.close()
    print("已验证手机布局、PNG 导出、实拍图输入和 WebM 视频下载")


if __name__ == "__main__":
    main()
