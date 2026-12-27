"""Exercise the merchant and platform entry points in a real desktop and mobile browser."""
import os
from pathlib import Path

from playwright.sync_api import sync_playwright, expect
from pilot import BASE, PASSWORD, ROOT, User, provision, setting


def sign_in(page, account, password):
    page.get_by_label("账号", exact=True).fill(account)
    page.get_by_label("密码", exact=True).fill(password)
    page.get_by_role("button", name="登录", exact=True).click()


def main():
    password = setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD")
    platform = User("platform", password)
    _, account = provision(platform, "qa-ui")
    out = ROOT / ".local" / "screens"
    out.mkdir(parents=True, exist_ok=True)
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
        page = browser.new_page(viewport={"width": 1380, "height": 900}, locale="zh-CN")
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.goto(BASE)
        sign_in(page, account, PASSWORD)
        expect(page.get_by_role("heading", name="运营工作台", exact=True)).to_be_visible()
        page.screenshot(path=str(out / "workspace.png"))
        page.get_by_role("button", name="使用调研样例").click()
        expect(page.get_by_role("combobox", name="供应商报价",exact=True)).not_to_have_value("")
        page.get_by_role("button", name="创建任务").click()
        expect(page.get_by_role("heading", name="选品报告")).to_be_visible(timeout=30000)
        page.reload()
        expect(page.get_by_role("heading",name="选品报告")).to_be_visible()
        assert page.get_by_role("button",name="打开商品档案").count()==2
        page.get_by_text("查看成本与证据",exact=False).first.click()
        expect(page.get_by_text("合成样本",exact=False).first).to_be_visible()
        page.get_by_role("button",name="打开商品档案").first.click()
        page.get_by_label("试卖售价",exact=True).fill("32")
        page.get_by_role("button",name="保存定价草案",exact=True).click()
        expect(page.get_by_text("内部定价草案已保存",exact=True)).to_be_visible()
        page.get_by_label("目标市场标题").fill("Packing cubes · pilot")
        page.get_by_role("button",name="保存草案").click()
        expect(page.get_by_text("内部刊登草案已保存")).to_be_visible()
        page.get_by_label("跟踪试卖预算与利润").check()
        page.get_by_label("复查标准").fill("演示核对每件利润")
        page.get_by_role("button",name="建立试卖计划").click()
        expect(page.get_by_text("试卖计划已保存",exact=True)).to_be_visible()
        expect(page.get_by_text("缺少该币种的订单实绩",exact=True)).to_be_visible()
        expect(page.get_by_text("实际广告费 / 预算",exact=True)).to_be_visible()
        page.get_by_role("link",name="企业资料",exact=True).click()
        expect(page.get_by_text("样例-供应商报价.csv",exact=True)).to_be_visible()
        page.set_viewport_size({"width":390,"height":844})
        page.get_by_role("link",name="工作台",exact=True).click()
        expect(page.get_by_role("heading",name="运营工作台",exact=True)).to_be_visible()
        assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"), "移动端出现水平溢出"
        page.screenshot(path=str(out / "workspace-mobile.png"),full_page=True)
        page.get_by_role("button",name="退出登录").click()
        page.goto(BASE+"/platform")
        sign_in(page,"platform",password)
        expect(page.get_by_role("heading",name="企业管理")).to_be_visible()
        page.get_by_role("button",name="套餐管理",exact=True).click()
        expect(page.get_by_role("heading",name="套餐管理")).to_be_visible()
        page.get_by_role("button",name="资源用量",exact=True).click()
        expect(page.get_by_role("heading",name="资源用量")).to_be_visible()
        expect(page.get_by_text("浏览器",exact=False).first).to_be_visible()
        assert not errors, errors
        browser.close()
    print("通过：企业登录、样例导入、委派任务、SSE 更新、刷新恢复、来源明细、定价与刊登草案、建立试卖计划、移动端布局与平台入口")


if __name__ == "__main__":
    main()
