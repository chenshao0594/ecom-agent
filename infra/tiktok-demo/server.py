"""Isolated, deterministic seller API fixture. No seller credentials or external calls."""
import actions
from email.parser import BytesParser
from email.policy import default
import hashlib
import hmac
import json
import os
import re
import time
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit
from uuid import uuid4
from zoneinfo import ZoneInfo

SECRET = os.getenv("TIKTOK_DEMO_SECRET", "")
SHOPS = "/authorization/202309/shops"
ORDERS = "/order/202309/orders/search"
PRODUCTS = "/product/202309/products/search"
INVENTORY = "/product/202309/inventory/search"
PRODUCT_ROWS = [
    ("7001", "8101", "TR-080", [("W1", 240, 12), ("W2", 16, 0)]),
    ("7002", "8102", "TR-112", [("W1", 30, 4)]),
    ("7003", "8103", "TR-126", [("W2", 0, 0)]),
]


def sign(text):
    return hmac.new(SECRET.encode(), text.encode(), hashlib.sha256).hexdigest()


def page(rows, query):
    size = min(100, max(1, int(query["page_size"])))
    start = int(query.get("page_token", "p0").removeprefix("p"))
    end = start + size
    return rows[start:end], ("p" + str(end)) if end < len(rows) else ""


class Partner(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def reply(self, status, data=None, code=0):
        payload = json.dumps({"code": code, "data": data or {}, "request_id": "demo-" + uuid4().hex}).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        if self.path == "/health":
            return self.reply(200)
        self.serve()

    def do_POST(self):
        self.serve()

    def serve(self):
        url = urlsplit(self.path)
        is_ads = url.path.startswith(actions.ADS)
        is_action = actions.supports(self.command, url.path)
        finance = self.command == "GET" and re.fullmatch(r"/finance/202501/orders/(T[0-9]{8}([123]))/statement_transactions", url.path)
        category = self.command == "GET" and re.fullmatch(r"/product/202309/categories/5001/(rules|attributes)", url.path)
        upload = self.command=="POST" and url.path=="/product/202309/images/upload"
        keyword = self.command=="GET" and re.fullmatch(r"/product/202611/search_videos/(600[123])/keywords",url.path)
        returns = self.command=="POST" and url.path=="/return_refund/202610/returns/search"
        issues = self.command=="GET" and re.fullmatch(r"/analytics/202611/product_scores/(700[123])/metrics/(ONRR|NBFR)/diagnosis",url.path)
        board = self.command=="GET" and url.path=="/analytics/202611/product_scores"
        score = self.command=="GET" and re.fullmatch(r"/analytics/202611/product_scores/(700[123])",url.path)
        performance = self.command=="GET" and url.path in ("/analytics/202611/shop_skus/performance","/analytics/202605/shop_products/performance","/analytics/202605/shop_videos/performance","/analytics/202609/shop_lives/performance")
        payments = self.command == "GET" and url.path == "/finance/202605/payments"
        statements = self.command == "GET" and url.path == "/finance/202309/statements"
        if not (is_ads or is_action or finance or category or statements or payments or upload or keyword or returns or issues or board or score or performance) and (self.command, url.path) not in {("GET", SHOPS), ("POST", ORDERS), ("POST", PRODUCTS), ("POST", INVENTORY)}:
            return self.reply(404, code=404)
        try:
            length = int(self.headers.get("Content-Length", 0))
            if length > (530000 if upload else 65536) or length < 0:
                return self.reply(400, code=400)
            binary = self.rfile.read(length)
            raw = "" if upload else binary.decode()
            q = {k: v[0] for k, v in parse_qs(url.query).items()}
            body = json.loads(raw) if raw else {}
            warehouse = actions.WAREHOUSE.fullmatch(url.path)
            purchase = warehouse or actions.PURCHASE.fullmatch(url.path)
            if purchase:
                scheme, token = self.headers.get("Authorization", "").split(" ",1)
                if scheme != "Bearer":
                    return self.reply(403,code=403)
            else:
                token = self.headers["Access-Token" if is_ads else "x-tts-access-token"]
            remote, market, token_sig = token.split(".")
            if not SECRET or not hmac.compare_digest(sign(remote+"."+market), token_sig):
                return self.reply(403, code=403)
            if purchase:
                if self.headers.get("X-ERP-Account") != remote:
                    return self.reply(403,code=403)
                if self.command=="POST" and (body["accountId"]!=remote or body["orderId"]!=purchase[1]
                        or self.headers.get("Idempotency-Key")!=body["operationId"]):
                    return self.reply(400,code=400)
                if warehouse:
                    status,result=actions.warehouse(self.command,remote,warehouse[1],body)
                else:
                    status,result = actions.seller(self.command, remote, url.path, body)
                return self.reply(status,{**result, "accountId":remote, "orderId":purchase[1]},code=0 if status==200 else status)
            if is_ads:
                status, result = actions.ads(self.command, remote, url.path, q, body)
                return self.reply(status, result, code=0 if status == 200 else status)
            signature = q.pop("sign")
            expected = sign(SECRET + url.path + "".join(k + q[k] for k in sorted(q)) + raw + SECRET)
            if not SECRET or q["app_key"] != "demo-app" or abs(time.time() - int(q["timestamp"])) > 300:
                return self.reply(403, code=403)
            if not hmac.compare_digest(expected, signature):
                return self.reply(403, code=403)
            cipher = "demo-" + remote
            if url.path == SHOPS:
                return self.reply(200, {"shops": [{"cipher": cipher, "id": remote, "region": market, "name": "TikTok Shop 合成店铺"}]})
            if upload:
                parts = BytesParser(policy=default).parsebytes(
                    ("Content-Type: "+self.headers["Content-Type"]+"\r\n\r\n").encode()+binary)
                fields = {x.get_param("name", header="content-disposition"): x.get_payload(decode=True)
                          for x in parts.iter_parts()}
                if fields.get("use_case")!=b"MAIN_IMAGE" or not fields.get("data",b"").startswith((b"\x89PNG",b"\xff\xd8")):
                    return self.reply(400,code=400)
                return self.reply(200,{"uri":"demo/"+remote+"/"+hashlib.sha256(fields["data"]).hexdigest(),"use_case":"MAIN_IMAGE"})
            if q.get("shop_cipher") != cipher:
                return self.reply(403, code=403)
            if (keyword or score) and (raw or set(q)!={"app_key","timestamp","shop_cipher"}):
                return self.reply(400,code=400)
            if returns:
                day = datetime.now(ZoneInfo("America/Los_Angeles")).date()-timedelta(days=1)
                order = "T"+day.strftime("%Y%m%d")+"1"
                token = q.get("page_token","")
                if (body != {"order_ids":[order]} or q.get("sort_field")!="create_time"
                        or q.get("sort_order")!="ASC" or q.get("page_size")!="50" or token not in ("","demo-next")):
                    return self.reply(400,code=400)
                row = {"order_id":order, "return_id":day.strftime("%Y%m%d")+("02" if token else "01"),
                       "return_type":"REFUND","return_reason_text":"商品破损",
                       "return_status":"RETURN_OR_REFUND_REQUEST_"+("COMPLETE" if token else "CANCEL"),
                       "update_time":int(datetime(day.year,day.month,day.day,18 if token else 16,tzinfo=timezone.utc).timestamp()),
                       "return_tracking_number":"omitted","buyer_user_id":"omitted"}
                return self.reply(200,{"return_orders":[row],"total_count":2,"next_page_token":"" if token else "demo-next"})
            if issues:
                if raw or int(q["page_size"])!=1:
                    return self.reply(400,code=400)
                product, metric = issues.groups()
                if product=="7003":
                    return self.reply(200,{"status":"NO_DATA"})
                column="review_rating" if metric=="ONRR" else "return_refund_reason"
                fields=["order_id","sku_id",column,"product_id","unrelated"]
                day=datetime.now(ZoneInfo("America/Los_Angeles")).date()-timedelta(days=1)
                order="T"+day.strftime("%Y%m%d")+"1"
                def row(number,value):
                    values=[number,"8101",value,product,"omitted"]
                    return [{"header_key":key,"value":v} for key,v in reversed(list(zip(fields,values)))]
                rows=[] if product=="7002" else [row(order,"2" if metric=="ONRR" else "商品破损"),
                                                row("T-NotSynced","1" if metric=="ONRR" else "发错规格")]
                part,token=page(rows,q)
                return self.reply(200,{"total_count":len(rows),"next_page_token":token,"product_id":product,
                    "metric_code":metric,"table":{"headers":[{"header_key":k} for k in fields],"rows":part}})
            if board:
                if raw or q.get("sort_field")!="order_count" or q.get("page_size")!="2" or q.get("page_token") not in ("1","2"):
                    return self.reply(400,code=400)
                def scored(product,name,count,share,value):
                    score_data={"score_value":value,"tier":"GOOD" if value=="4.6" else "FAIR"} if value else {"status":"NO_DATA"}
                    return {"product_info":{"product_id":product,"product_name":name},"score":score_data,
                            "order_count":count,"order_share":share}
                rows=[scored("7001","压缩收纳袋",75,"0.75","4.6"),scored("7002","旅行洗漱包",25,"0.25","3.1"),
                      scored("7003","行李保护套",0,"0",None)]
                return self.reply(200,{"items":rows[:2] if q["page_token"]=="1" else rows[2:]})
            if keyword:
                if market!="US":
                    return self.reply(400,code=400)
                words={"6001":["旅行收纳","packing cubes"],"6002":[],"6003":["旅行洗漱包"]}
                return self.reply(200,{"video_id":keyword[1],"keywords":words[keyword[1]]})
            if score:
                if score[1]=="7003":
                    return self.reply(200,{"status":"NO_DATA","metrics":[]})
                metrics=[{"metric_code":"ONRR","value_unit":"PERCENT","value":"1.20" if score[1]=="7001" else "0",
                          "weight":"0.35","score":"4.1","top_quarter_value":"0.85","bottom_quarter_value":"2"},
                         {"metric_code":"NBFR","value_unit":"PERCENT"},
                         {"metric_code":"PRR","value_unit":"PERCENT","value":"96.2","target":"95"}]
                return self.reply(200,{"product_info":{"product_id":score[1]},"metrics":metrics})
            if performance:
                live="shop_lives" in url.path
                sku="shop_skus" in url.path
                if q["currency_mode" if sku else "currency"]!="LOCAL" or q["sort_field"]!=("GMV" if sku else "live_attributed_gmv" if live else "gmv") or q["sort_order"]!="DESC":
                    return self.reply(400,code=400)
                until = datetime.fromisoformat(q["end_date_lt"])-timedelta(days=1)
                unit = {"GB":"GBP","US":"USD"}.get(market,"EUR")
                if sku:
                    if "currency" in q or "product_status_filter" in q:
                        return self.reply(400,code=400)
                    rows=[{"sku_id":i,"product_id_string":p,"listing_status":"LIVE","sku_orders":n,
                           "gmv":{"currency":unit,"amount":str(v)},"gross_sales":{"currency":unit,"amount":str(v)},
                           **({"units_sold":n} if n else {})}
                          for (p,i,_,_),(n,v) in zip(PRODUCT_ROWS,[(12,360),(2,50),(0,0)])]
                    part,token=page(rows,q)
                    return self.reply(200,{"skus":part,"next_page_token":token,"latest_available_date":until.date().isoformat()})
                def metrics(v,n,k,c):
                    return {"gmv":{"amount":str(v),"currency":unit},"sku_orders":n,"items_sold":n,
                            "product_impressions":k,"product_clicks":c,"add_cart_count":n*2}
                if live:
                    account=q["account_type"]
                    if account not in ("OFFICIAL_ACCOUNTS","MARKETING_ACCOUNTS","AFFILIATE_ACCOUNTS"):
                        return self.reply(400,code=400)
                    if not 1<=int(q["page_size"])<=100:
                        return self.reply(400,code=400)
                    start=int(until.replace(hour=15,tzinfo=timezone.utc).timestamp())
                    def session(i,title,value,n,views,k,c):
                        at=start+i*5400
                        return {"id":str(5001+i),"title":title,"start_time":str(at),"end_time":str(at+3600),
                                "traffic":{"views":views,"product_impressions":k,"product_clicks":c},
                                "interaction_performance":{"comments":n*6,"likes":views//4},
                                "sales_performance":{"live_attributed_gmv":{"amount":str(value),"currency":unit},
                                                    "live_attributed_sku_orders":n,"live_attributed_items_sold":n+int(n>0)}}
                    rows=[session(0,"打包技巧直播",288,12,780,1200,100),
                          session(1,"收纳袋答疑",80,4,400,800,40),session(2,"出行预告",0,0,90,0,0)]
                    if account!="OFFICIAL_ACCOUNTS":
                        affiliate=account=="AFFILIATE_ACCOUNTS"
                        for i,row in enumerate(rows):
                            row.pop("id")
                            row["creator"]={"open_id":"demo-host-"+str(i),"user_name":"demo-private"}
                            row["title"]=("联盟达人" if affiliate else "营销账号")+" · "+row["title"]
                            if affiliate:
                                row.pop("interaction_performance")
                                if i==2:
                                    row.pop("traffic")
                    part,token=page(rows,q)
                    return self.reply(200,{"live_stream_sessions":part,"next_page_token":token,"total_count":len(rows),
                                           "latest_available_date":until.date().isoformat()})
                if "shop_videos" in url.path:
                    if q["account_type"]!="ALL":
                        return self.reply(400,code=400)
                    def video(i,title,author,value,n,k,c,products):
                        return {"id":str(i),"title":title,"views":2*k,
                                "products":[{"id":str(x)} for x in products],
                                "creator":{"creator_id":author,"author_type":"AFFILIATE" if author=="C1" else "OFFICIAL"},
                                **metrics(value,n,k,c)}
                    rows=[video(6001,"行李箱空间实测","C1",180,6,800,54,[7001,7002]),
                          video(6002,"压缩袋收纳步骤","C1",90,3,500,36,[7001]),
                          video(6003,"旅行洗漱包开箱","C2",25,1,300,16,[7002])]
                    part,token=page(rows,q)
                    return self.reply(200,{"videos":part,"next_page_token":token,"total_count":len(rows),
                                           "latest_available_date":until.date().isoformat()})
                rows = [{"id":"7001","total_performance":metrics(360,12,12000,1000)},
                        {"id":"7002","total_performance":metrics(50,2,1600,92)},
                        {"id":"7003","total_performance":metrics(0,0,0,0)}]
                part, token = page(rows,q)
                return self.reply(200,{"products":part,"next_page_token":token,"total_count":len(rows),
                                      "latest_available_date":until.date().isoformat()})
            if payments:
                if q["sort_field"] != "create_time" or q["sort_order"] != "ASC":
                    return self.reply(400, code=400)
                rows = [{"id":"P"+str(i),"create_time":int(q["create_time_ge"])+i,"status":status,
                         "amount":{"value":v,"currency":"USD"},
                         "settlement_amount":{"value":"45" if i==2 else v,"currency":"EUR" if i==2 else "USD"}}
                        for i,(v,status) in enumerate([("37.00","PAID"),("50.00","PAID"),("20","PROCESSING"),("40","FAILED")],1)]
                part, token = page(rows, q)
                return self.reply(200, {"payments":part,"next_page_token":token})
            if statements:
                if q["sort_field"] != "statement_time" or q["sort_order"] != "ASC":
                    return self.reply(400, code=400)
                rows = [{"id":"S"+str(i),"statement_time":int(q["statement_time_ge"])+i,
                         "settlement_amount":v,"currency":"USD","payment_status":status,"payment_id":"P"+str(i)}
                        for i,(v,status) in enumerate([("37.00","PAID"),("50.00","PAID"),("20.00","PROCESSING")],1)]
                part, token = page(rows, q)
                return self.reply(200, {"statements":part,"next_page_token":token})
            if category:
                if market == "US" and q.get("category_version") != "v2":
                    return self.reply(400, code=400)
                if category.group(1) == "attributes":
                    return self.reply(200, {"attributes": [{"id": "1", "type": "PRODUCT_PROPERTY", "is_required": True, "name": "面料"}]})
                return self.reply(200, {"package_dimension": {"is_required": True},
                                        "product_certifications": [{"id": "2", "name": "演示质检单", "is_required": True, "expiration_date": {"is_required": True}}]})
            if finance:
                order = finance.group(1)
                index = int(finance.group(2))
                payload = {"order_id": order, "currency": "USD", "sku_transactions": []}
                follow_up = q.get("demo_revision") == "2"
                if index != 3 or follow_up:
                    revenue, fees, shipping, net = (30, 3, 5, 22) if index == 1 else (24, 2, 4, 18)
                    if follow_up and index == 1:
                        fees, net = 5, 20
                    elif follow_up and index == 3:
                        revenue, fees, shipping, net = 0, 1, 0, -1
                    payload.update(revenue_amount=str(revenue), fee_and_tax_amount=str(fees),
                                   shipping_cost_amount=str(shipping), settlement_amount=str(net),
                                   sku_transactions=[{"statement_id": "S"+order, "sku_id": str(8100+index),
                                                      "quantity": "1", "settlement_amount": str(net)}])
                return self.reply(200, payload)
            if is_action:
                status, result = actions.seller(self.command, remote, url.path, body)
                return self.reply(status, result, code=0 if status == 200 else status)
            yesterday = datetime.now(ZoneInfo("America/Los_Angeles")).date() - timedelta(days=1)
            moment = int(datetime.combine(yesterday, datetime.min.time(), timezone.utc).timestamp()) + 20 * 3600
            if url.path == ORDERS:
                rows = [{"id": "T"+yesterday.strftime("%Y%m%d")+str(i), "status": status, "create_time": moment+i,
                         "update_time": moment+i+1, "payment": {"currency": "USD", "total_amount": amount},
                         "line_items": [{"id": str(3100+i), "sku_id": str(8100+i), "seller_sku": PRODUCT_ROWS[i-1][2],
                                         "product_id": str(7000+i), "sale_price": amount}]}
                        for i, (status, amount) in enumerate([("COMPLETED", "32.00"), ("DELIVERED", "25.00"), ("CANCELLED", "0.00")], 1)]
                rows = [o for o in rows if body["update_time_ge"] <= o["update_time"] < body["update_time_lt"]]
                part, token = page(rows, q)
                return self.reply(200, {"orders": part, "total_count": len(rows), "next_page_token": token})
            if url.path == PRODUCTS:
                rows = [{"id": p[0]} for p in PRODUCT_ROWS if body["create_time_ge"] <= moment-86400 <= body["create_time_le"]]
                if body["create_time_ge"] <= moment-86400 <= body["create_time_le"]:
                    rows.extend({"id": key} for key, item in actions.read(remote)["products"].items()
                                if key.startswith("79") and item["status"] == "ACTIVATE")
                part, token = page(rows, q)
                return self.reply(200, {"products": part, "total_count": len(rows), "next_page_token": token})
            rows = [{"product_id": p, "skus": [{"id": sku, "seller_sku": name,
                    "warehouse_inventory": [{"warehouse_id": w, "available_quantity": a, "committed_quantity": c} for w,a,c in stock]}]}
                    for p,sku,name,stock in PRODUCT_ROWS if p in body["product_ids"]]
            for key, product in actions.read(remote)["products"].items():
                if key.startswith("79") and key in body["product_ids"]:
                    rows.append({"product_id": key, "skus": [
                        {"id": sku["id"], "seller_sku": sku["seller_sku"], "warehouse_inventory": sku["inventory"]}
                        for sku in product["skus"]]})
            self.reply(200, {"inventory": rows})
        except (ValueError, TypeError, KeyError, AttributeError):
            self.reply(400, code=400)


if __name__ == "__main__":
    ThreadingHTTPServer((os.getenv("DEMO_LISTEN", "0.0.0.0"), int(os.getenv("DEMO_PORT", "8090"))), Partner).serve_forever()
