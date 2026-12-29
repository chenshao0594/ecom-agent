"""Create a UK listing with two sizes, three warehouses and an approved gallery, using the synthetic receiver."""
import os
from playwright.sync_api import expect, sync_playwright
from pilot import BASE, ROOT, PASSWORD, User, provision, setting
from controlled_actions import proposal, approve
from workspace_ui import sign_in

platform = User("platform", setting("PLATFORM_PASSWORD") or setting("DEMO_PASSWORD"))
user, tenant = provision(platform, "qa-variants")
user.api("POST", "/shops", json={"id":"uk","name":"英国","market":"GB","timeZone":"Europe/London"})


def sample(kind, filename):
    first = "\n".join((ROOT/"examples"/filename).read_text().splitlines()[:2])+"\n"
    raw = first.replace(",US,", ",GB,").replace(",USD,USD,", ",GBP,GBP,")
    return user.api("POST","/materials",data={"shop":"uk","kind":kind},
                    files={"file":(filename,raw.encode(),"text/csv")})["id"]


job = user.task(shop="uk", wanted=1, quoteId=sample("QUOTE","quotes.csv"), evidenceId=sample("EVIDENCE","evidence.csv"))
product = user.wait(job["id"],"DELIVERED")["report"]["items"][0]["productId"]
user.api("PUT","/products/"+product+"/draft",json={"title":"Travel cubes UK","description":"Travel packing bag",
         "checks":"已核对尺寸","expectedVersion":0})
path = "/shops/uk/actions"
assert user.api("GET",path)["draftCurrency"]=="GBP"
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM_EXECUTABLE") or None)
    page = browser.new_page()
    png = page.evaluate("""() => {
        const c=document.createElement('canvas'); c.width=c.height=360;
        const ctx=c.getContext('2d');ctx.fillStyle='navy';ctx.fillRect(50,50,250,230);
        return c.toDataURL().split(',')[1]
    }""")
    photos=page.evaluate("""() => ['teal','orange'].map(color=>{
        const c=document.createElement('canvas'); c.width=c.height=360;
        const ctx=c.getContext('2d');ctx.fillStyle=color;ctx.fillRect(20,30,280,200);
        return c.toDataURL().split(',')[1]
    })""")
    spec = {"galleryData":photos,"imageUri":"local-upload","gallery":["demo/side","demo/back"],"imageData":png,"category":"5001","warehouse":"701","extraWarehouses":["702","703"],"kilograms":0.35,
            "variants":{"attribute":"9","additionalAttributes":["10"],"rows":[{"sku":"TR-080","value":"Blue","options":["S"],"price":24},
                                                {"sku":"TR-080-R","value":"Blue","options":["M"],"price":25}]}}
    form = proposal("CREATE_DRAFT",product,productId=product,amount=24,currency="GBP",
                    draftSpec=spec,listingChecks="样图已有授权，核对类目和仓库")
    user.api("POST",path,json={**form,"currency":"USD"},status=400)
    user.api("POST",path,json={**form,"draftSpec":{**spec,"extraWarehouses":["701"]}},status=400)
    user.api("POST",path,json={**form,"draftSpec":{**spec,"gallery":["demo/a","demo/a"]}},status=400)
    user.api("POST",path,json={**form,"draftSpec":{**spec,"imageData":"YWJj"}},status=400)
    user.api("POST",path,json={**form,"draftSpec":{**spec,"galleryData":[png]}},status=400)
    user.api("POST",path,json={**form,"draftSpec":{**spec,"gallery":["demo/"+str(n) for n in range(7)]}},status=400)
    target = path+"/"+user.api("POST",path,json=form)["id"]
    assert not user.api("GET",target)["image"].get("remote_uri")
    approve(user,target)
    user.api("POST",target+"/execute")
    user.api("POST",target+"/execute")
    record = user.api("GET",target)
    assert record["state"]=="CONFIRMED", record["events"][-1]["note"]
    read = record["events"][-1]["evidence"]["values"]
    assert read["imageUri"]==record["image"]["remote_uri"] and read["imageUri"].startswith("demo/")
    images=record["galleryImages"]
    assert len(images)==2 and all(item["upload_ref"] for item in images)
    assert read["gallery"].splitlines()==["demo/side","demo/back",images[0]["remote_uri"],images[1]["remote_uri"]]
    assert read["warehouse"]=="701|702|703"
    assert read["currency"]=="GBP" and read["variants"]=="TR-080|Blue|S|24\nTR-080-R|Blue|M|25"
    page.goto(BASE)
    sign_in(page,tenant,PASSWORD)
    expect(page.get_by_role("heading",name="运营工作台",exact=True)).to_be_visible()
    page.get_by_label("当前店铺").select_option("uk")
    page.goto(BASE+"/#/"+tenant+"/actions/"+record["id"])
    picture=page.get_by_alt_text("待核对的商品主图")
    expect(picture).to_be_visible()
    for n in (1,2):
        expect(page.get_by_alt_text("待核对的商品附图 "+str(n))).to_be_visible()
    assert picture.evaluate("(img)=>img.naturalWidth") == 360
    expect(page.get_by_text("已保存平台草稿",exact=False)).to_contain_text(read["productId"])
    page.goto(BASE+"/#/"+tenant+"/actions")
    page.get_by_role("button",name="新建申请").click()
    page.get_by_label("操作类型").select_option("CREATE_DRAFT")
    expect(page.get_by_label("币种",exact=True)).to_have_value("GBP")
    page.get_by_role("button",name="增加商品规格").click()
    expect(page.get_by_label("规格值",exact=True)).to_have_count(2)
    page.get_by_role("button",name="增加销售属性").click()
    page.get_by_label("销售属性 2 ID").fill("10")
    expect(page.get_by_label("属性 10 规格值")).to_have_count(2)
    page.set_viewport_size({"width":390,"height":844})
    assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
    browser.close()
print("英国站币种校验、图片格式拒绝、审批后上传主图、图集顺序、多属性三仓零库存、乱序查回与防重复通过")
