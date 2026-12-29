"""Exercise the merchant and platform entry points in a real desktop and mobile browser."""
import os
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

from playwright.sync_api import sync_playwright, expect
from pilot import BASE, PASSWORD, ROOT, User, provision, setting


def sign_in(page, account, password, tenant=None):
    if "/platform" not in page.url:
        page.get_by_label("企业简称", exact=True).fill(tenant or ("voyage" if account == "admin" else account))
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
        page.get_by_label("单款首批资金上限").fill("2000")
        failures=[]
        def interrupt(route):
            failures.append(route.request.url)
            route.fulfill(status=503,json={"message":"验收临时故障"})
        page.route("**/tasks/*/events?after=*",interrupt,times=1)
        page.get_by_role("button", name="创建任务").click()
        expect(page.get_by_role("heading", name="选品报告")).to_be_visible(timeout=30000)
        assert failures, "未触发事件流临时故障"
        report_url = page.url
        log = page.get_by_role("region", name="操作用量")
        expect(log).to_contain_text("0 Token · 未调用模型")
        expect(log).to_contain_text("耗时")
        page.get_by_role("button", name="任务中心", exact=True).click()
        log.get_by_role("button", name="查看任务结果", exact=False).first.click()
        expect(page).to_have_url(report_url)
        expect(page.get_by_role("heading",name="选品报告")).to_be_visible()
        page.reload()
        expect(page.get_by_role("heading",name="选品报告")).to_be_visible()
        assert page.get_by_role("button",name="打开商品档案").count()==2
        expect(page.get_by_label("首批投入测算").first).to_contain_text("预算内")
        page.get_by_text("查看成本与证据",exact=False).first.click()
        expect(page.get_by_text("合成样本",exact=False).first).to_be_visible()
        page.get_by_role("button",name="打开商品档案").first.click()
        page.get_by_label("试卖售价",exact=True).fill("32")
        page.get_by_label("首批备货数量").fill("150")
        page.get_by_label("首轮广告预留").fill("300")
        page.get_by_role("button",name="保存定价草案",exact=True).click()
        expect(page.get_by_text("内部定价草案已保存",exact=True)).to_be_visible()
        expect(page.get_by_label("首批投入测算").last).to_contain_text("150 件")
        page.get_by_role("button",name="生成上架资料预览").click()
        expect(page.get_by_role("heading",name="发布计划")).to_be_visible()
        expect(page.locator("section").filter(has=page.get_by_role("heading",name="上架资料生成"))).to_contain_text("首批 150 件")
        page.get_by_role("button",name="采用预览并更新草案").click()
        expect(page.get_by_text("上架资料已采用并保存为草案")).to_be_visible()
        page.reload()
        expect(page.get_by_text("已采用的生成版本")).to_be_visible()
        page.get_by_label("目标市场标题").fill("Packing cubes · pilot")
        page.get_by_role("button",name="保存草案").click()
        expect(page.get_by_text("内部刊登草案已保存")).to_be_visible()
        page.get_by_label("跟踪试卖预算与利润").check()
        expect(page.get_by_label("试卖起始日")).to_have_value(str(datetime.now(ZoneInfo("America/Los_Angeles")).date()))
        page.get_by_label("复查标准").fill("演示核对每件利润")
        page.get_by_role("button",name="建立试卖计划").click()
        expect(page.get_by_text("试卖计划已保存",exact=True)).to_be_visible()
        expect(page.get_by_text("缺少该币种的订单实绩",exact=True)).to_be_visible()
        expect(page.get_by_text("实际广告费 / 预算",exact=True)).to_be_visible()
        page.get_by_role("link",name="企业资料",exact=True).click()
        expect(page.get_by_text("样例-供应商报价.csv",exact=True)).to_be_visible()
        page.get_by_label("资料类型").select_option("OBSERVATION")
        page.get_by_role("button",name="导入该类型合成样例").click()
        expect(page.get_by_text("已导入 1 行。")).to_be_visible()
        page.get_by_role("link",name="经营分析",exact=True).click()
        page.get_by_label("经营日期").fill("2026-10-21")
        page.get_by_role("button",name="按最新资料生成").click()
        brief=page.get_by_label("每日经营行动清单")
        expect(brief.get_by_text("1. TR-080 可能断货")).to_be_visible()
        first=brief.locator("article").first
        expect(first).to_contain_text("预计缺口 80 件")
        first.get_by_label("行动方案").fill("核对在途后调拨")
        first.get_by_role("button",name="批准方案").click()
        expect(brief.get_by_text("行动已记录 · 已批准")).to_be_visible()
        first.get_by_label("处理备注（暂缓时必填）").fill("等待仓库确认到仓日期")
        first.get_by_role("button",name="暂缓",exact=True).click()
        expect(brief.get_by_text("行动已记录 · 已暂缓")).to_be_visible()
        page.reload()
        page.get_by_label("经营日期").fill("2026-10-21")
        expect(brief.locator("article").first.get_by_label("处理备注（暂缓时必填）")).to_have_value("等待仓库确认到仓日期")
        page.set_viewport_size({"width":390,"height":844})
        page.get_by_role("link",name="运营工作台",exact=True).click()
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
        expect(page.get_by_role("region",name="模型并发")).to_contain_text("单企业上限")
        expect(page.locator(".record").get_by_text("浏览器",exact=False).first).to_be_visible()
        assert not errors, errors
        browser.close()
    print("通过：企业登录、样例导入、委派任务、SSE 更新、刷新恢复、首批投入复算、上架预览采用和手工编辑、每日清单生成与批准暂缓、建立试卖计划、移动端布局与平台入口")


if __name__ == "__main__":
    main()
