package cn.ecom.pilot;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.springframework.stereotype.Component;
import static cn.ecom.pilot.Store.*;
import static cn.ecom.pilot.ActionGateway.field;

/** WMS account and warehouse pools are managed by the merchant. No TikTok inventory write. */
@Component
class WarehouseLocks {
    private final Store s;
    private final TikTokShop shops;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    WarehouseLocks(Store s,TikTokShop shops) { this.s=s;this.shops=shops; }
    ErpOrders.Profile profile(String tenant,String shop,String mode) {
        if ("LIVE".equals(mode)) return ErpOrders.profile(shops.warehouse(tenant,shop));
        if (!"DEMO".equals(mode) || !shops.modes(tenant,shop).contains("DEMO")) throw conflict("仓库来源已失效");
        String market=(String)s.one("select market from shop where tenant=? and id=?",tenant,shop).get("market");
        var a=shops.account(tenant,shop,market,"DEMO");
        return new ErpOrders.Profile(a.remoteId(),a.origin().toString(),a.token(),a.remoteId());
    }
    record Command(String id,String sku,String pool,long units,boolean lock,ErpOrders.Profile profile) {
        String goal() { return lock?"LOCKED":"RELEASED"; }
    }
    record Receipt(String status,String reference) {}
    Receipt reconcile(Command cmd,boolean verifyOnly) {
        try {
            var p=cmd.profile;
            String op=cmd.id+"-"+cmd.goal();
            var uri=URI.create(p.origin()+"/v1/inventory-locks/"+cmd.id);
            var payload=Map.of("accountId",p.account(),"orderId",cmd.id,"operationId",op,"sku",cmd.sku,
                    "pool",cmd.pool,"units",cmd.units,"status",cmd.goal());
            var req=HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8))
                    .header("Authorization","Bearer "+p.token()).header("X-ERP-Account",p.account());
            if (!verifyOnly) try {
                http.send(req.copy().header("Idempotency-Key",op).header("Content-Type","application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(s.encode(payload))).build(),HttpResponse.BodyHandlers.discarding());
            } catch (IOException ignored) { /* Only the independent GET confirms a side effect. */ }
            var response=http.send(req.GET().build(),HttpResponse.BodyHandlers.ofInputStream());
            try (var body=response.body()) {
                var bytes=body.readNBytes(65537);
                if (response.statusCode()!=200 || bytes.length>65536) throw conflict("仓库查回失败");
                var result=s.json.readTree(bytes);
                var data=result.path("data");
                String status=field(data,"status"),ref=field(result,"request_id");
                if (result.path("code").asInt(-1)!=0 || !ref.matches("[a-zA-Z0-9._:-]{1,160}")
                        || !cmd.goal().equals(status) && !(cmd.lock && "REJECTED".equals(status))) throw conflict("仓库状态未核实");
                for (var entry:payload.entrySet()) {
                    if (!entry.getKey().equals("status") && !entry.getValue().toString().equals(field(data,entry.getKey())))
                        throw conflict("仓库回执明细与申请不符");
                }
                return new Receipt(status,ref);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw conflict("仓库请求中断，请按原单重试核对");
        } catch (IOException e) { throw conflict("未取得仓库回执，请按原单重试核对"); }
    }
}
