"""Concurrent holds against isolated demo inventory. Release only the reservation made by this test."""
from concurrent.futures import ThreadPoolExecutor
from pilot import User, setting

admin = User("admin", setting("DEMO_PASSWORD"))
admin.base = "/api/w/voyage"
reader = User("voyage-reader", setting("DEMO_PASSWORD"), tenant="voyage")
reader.base = admin.base
products = {p["shop_id"]: p["id"] for p in admin.api("GET", "/products") if p["sku"] == "TR-080"}
paths = ["/products/" + products[key] + "/sites" for key in ("us", "west-gb")]
views = [admin.api("GET", url) for url in paths]
assert all(v["free"]["SHARED"] == 240 for v in views)
assert "free" not in reader.api("GET", paths[0])
def attempt(i):
    return admin.client.put(admin.base+paths[i]+"/allocation",
                            json={"revision":views[i]["link"]["revision"],"pool":"SHARED","units":150}).status_code

with ThreadPoolExecutor(2) as pool:
    codes = list(pool.map(attempt, range(2)))
try:
    assert sorted(codes)==[200,409], codes
    i = codes.index(200)
    assert attempt(i)==409
    assert admin.api("GET",paths[1-i])["free"]["SHARED"]==90
    locks=paths[i]+"/locks"
    application={"revision":views[i]["link"]["revision"]+1,"pool":"SHARED","units":150}
    reader.api("POST",locks,json=application,status=403)
    cancelled=locks+"/"+admin.api("POST",locks,json=application)["id"]
    admin.api("POST",cancelled+"/cancel")
    admin.api("POST",cancelled+"/approve",status=409)
    order=locks+"/"+admin.api("POST",locks,json=application)["id"]
    admin.api("POST",locks,json=application,status=409)
    admin.api("POST",order+"/verify",status=409)
    reader.api("POST",order+"/verify",status=403)
    admin.api("PUT",paths[i]+"/allocation",json={**application,"units":0},status=409)
    admin.api("POST",order+"/approve")
    admin.api("POST",order+"/approve")
    active=admin.api("GET",paths[i])["locks"][0]
    assert active["state"]=="LOCKED" and active["lock_ref"]
    admin.api("POST",order+"/cancel",status=409)
    admin.api("POST",order+"/release")
    admin.api("POST",order+"/release")
    done=admin.api("GET",paths[i])["locks"][0]
    assert done["state"]=="RELEASED" and done["release_ref"]
    assert admin.api("GET",paths[i])["free"]["SHARED"]==90
    info = admin.api("GET",paths[i])["link"]
    admin.api("PUT",paths[i],json={"revision":info["revision"],"pools":{}},status=409)
finally:
    for i,code in enumerate(codes):
        if code==200:
            admin.api("PUT",paths[i]+"/allocation",json={"revision":views[i]["link"]["revision"]+1,"pool":"SHARED","units":0})
assert admin.api("GET",paths[0])["free"]["SHARED"]==240
print("仓库锁库与释放查回、共享库存并发预留、授权隔离、旧版冲突、解除保护和释放已通过")
