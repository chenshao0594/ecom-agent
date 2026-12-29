"""Independent simulated receivers for listing, pricing, campaign budgets and purchase orders."""
import hashlib
import json
import os
import re
import tempfile
import threading
from pathlib import Path

ROOT = Path(os.environ.get("DEMO_STATE_DIR", "/state"))
LOCK = threading.Lock()
PRODUCT = re.compile(r"/product/202309/products/(700[1-3]|79[0-9]{2,12})(/(partial_edit|prices/update))?")
WAREHOUSE = re.compile(r"/v1/inventory-locks/([a-f0-9-]{36})")
PURCHASE = re.compile(r"/v1/purchase-orders/([A-Za-z0-9][A-Za-z0-9_-]{0,79})")
ADS = "/open_api/v1.3/"


def state_file(shop):
    return ROOT / (hashlib.sha256(shop.encode()).hexdigest() + ".json")


def read(shop):
    path = state_file(shop)
    return json.loads(path.read_text()) if path.exists() else {"products": {}, "purchases": {}, "budget": "100"}


def save(shop, state):
    ROOT.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile("w", dir=ROOT, delete=False) as out:
        json.dump(state, out)
        out.flush()
        os.fsync(out.fileno())
    os.replace(out.name, state_file(shop))


def initial_product(key):
    draft = key.startswith("79")
    idx = 0 if draft else int(key[-1])-1
    sku = {"id": "8"+key[1:] if draft else str(8101+idx), "seller_sku": ["TR-080", "TR-112", "TR-126"][idx],
           "price": {"currency": "USD", "sale_price": "30"}, "inventory": []}
    return {"id": key, "status": "DRAFT" if draft else "ACTIVATE", "title": "Sample packing cubes",
            "description": "Seller draft", "main_images": [{"uri": "demo/packing-cubes"}], "update_time": 1,
            "product_attributes": [] if key == "7997" else [{"id": "1", "values": [{"name": "Polyester"}]}],
            "certifications": [] if key == "7997" else [{"id": "2", "expiration_date": 1609459200 if key == "7996" else 4102444800, "files": [{"id": "demo-proof"}]}],
            "package_dimensions": {"length": "20", "width": "10", "height": "5", "unit": "CENTIMETER"},
            "category_chains": [{"id": "5001"}], "skus": [sku]}


def supports(method, path):
    m = PRODUCT.fullmatch(path)
    return bool(WAREHOUSE.fullmatch(path) or (method == "POST" and path == "/product/202309/products") or (m and ((method == "GET" and not m[3]) or (method == "POST" and m[3])))
                or (PURCHASE.fullmatch(path) and method in {"GET", "POST"}))


def seller(method, shop, path, body):
    with LOCK:
        state = read(shop)
        if path == "/product/202309/products" and method == "POST":
            sku = body["skus"][0]
            if body["save_mode"] != "AS_DRAFT" or any(w["quantity"] != 0 for x in body["skus"] for w in x["inventory"]):
                return 400, {}
            lost = body["main_images"][0]["uri"] == "demo/lost-draft"
            key = "799500" if lost else "79" + str(1000000000 + len(state["products"]))
            if key in state["products"]:
                return 409, {}
            item = initial_product(key)
            item.update(title=body["title"], description=body["description"], external_product_id=body["external_product_id"],
                        main_images=body["main_images"], category_chains=[{"id": body["category_id"]}],
                        product_attributes=[], certifications=[], package_dimensions={}, package_weight=body["package_weight"])
            item["skus"] = [{"id":str(int("8"+key[1:])*100+i), "seller_sku":x["seller_sku"],
                             "inventory":list(reversed(x["inventory"])), "sales_attributes":list(reversed(x.get("sales_attributes", []))),
                             "price":{"currency":x["price"]["currency"],"sale_price":x["price"]["amount"]}}
                            for i,x in reversed(list(enumerate(body["skus"])))]
            state["products"][key] = item
            save(shop, state)
            return (503, {}) if lost else (200, {"product_id": key})
        po = PURCHASE.fullmatch(path)
        if po:
            old = state["purchases"].get(po[1])
            if method == "GET":
                return 200, old or {"status": "NOT_PLACED"}
            if old:
                return (200, old) if old["operationId"] == body["operationId"] else (409, {})
            order = body["order"]
            accepted = {k: order[k] for k in ("supplier", "quantity", "unitPrice", "currency", "total")}
            accepted.update(status="ACCEPTED", sku=order["sellerSku"], operationId=body["operationId"], receipt="SUP-"+po[1])
            state["purchases"][po[1]] = accepted
            save(shop, state)
            if po[1].startswith("DEMO-LOST-REPLY-"):
                return 503, {}
            return 200, accepted
        match = PRODUCT.fullmatch(path)
        key = match[1]
        product = state["products"].get(key) or initial_product(key)
        if method == "GET":
            if key == "7998" and product["status"] == "PENDING":
                if state.get("listing_review_observed"):
                    product["status"] = "ACTIVATE"
                    product["update_time"] += 1
                state["listing_review_observed"] = True
                save(shop, state)
            return 200, product
        if match[3] == "partial_edit":
            if product["status"] != "DRAFT" or body.get("save_mode") != "LISTING":
                return 409, {}
            status = {"7998": "PENDING", "7999": "FAILED"}.get(key, "ACTIVATE")
            product.update(title=body["title"], description=body["description"], status=status)
        else:
            item = body["skus"][0]
            sku = product["skus"][0]
            if product["status"] != "ACTIVATE" or item["id"] != sku["id"] or item["price"]["currency"] != "USD":
                return 409, {}
            sku["price"]["sale_price"] = item["price"]["amount"]
        product["update_time"] += 1
        state["products"][key] = product
        save(shop, state)
        return 200, {}


def ads(method, shop, path, query, body):
    account = "A" + shop
    with LOCK:
        state = read(shop)
        if method == "GET" and path == ADS + "advertiser/info/" and json.loads(query["advertiser_ids"]) == [account]:
            return 200, {"list": [{"advertiser_id": account, "currency": "USD", "timezone": "America/Los_Angeles"}]}
        if method == "GET" and path == ADS + "report/integrated/get/" and query.get("advertiser_id") == account:
            page = int(query["page"])
            if page not in (1, 2) or query["start_date"] != query["end_date"] or query["data_level"] != "AUCTION_CAMPAIGN":
                return 400, {}
            metrics = {"spend": "60.00", "clicks": "1000", "impressions": "12000"} if page == 1 else {
                       "spend": "12.50", "clicks": "0", "impressions": "800"}
            return 200, {"page_info":{"page":page,"total_page":2,"total_number":2},
                         "list":[{"dimensions":{"campaign_id":str(9000+page)},"metrics":metrics}]}
        if method == "GET" and path == ADS + "campaign/get/" and query.get("advertiser_id") == account:
            ids = json.loads(query["filtering"])["campaign_ids"]
            return 200, {"list": [{"advertiser_id": account, "campaign_id": "9001", "budget_mode": "BUDGET_MODE_DAY",
                                   "budget": state["budget"]}] if ids == ["9001"] else []}
        if method == "POST" and path == ADS + "campaign/update/" and body.get("advertiser_id") == account and body.get("campaign_id") == "9001":
            state["budget"] = str(body["budget"])
            save(shop, state)
            return 200, {}
        return 404, {}

def warehouse(method, shop, key, body):
    with LOCK:
        state = read(shop)
        holds = state.setdefault("warehouse", {})
        old = holds.get(key)
        if method == "GET":
            return (200, old) if old else (404, {})
        goal = body["status"]
        if body["operationId"] != key+"-"+goal or goal not in ("LOCKED","RELEASED"):
            return 400, {}
        if old:
            if any(body[k]!=old[k] for k in ("sku","units","pool","orderId","accountId")):
                return 409, {}
            if goal==old["status"]:
                return 200, old
            if goal!="RELEASED" or old["status"]!="LOCKED":
                return 409, {}
        elif goal=="LOCKED":
            used=sum(h["units"] for h in holds.values()
                     if h["status"]=="LOCKED" and h["sku"]==body["sku"] and h["pool"]==body["pool"])
            if used+body["units"]>240:
                body["status"]="REJECTED"
        else:
            return 409, {}
        holds[key]=body
        save(shop,state)
        return 200,body
