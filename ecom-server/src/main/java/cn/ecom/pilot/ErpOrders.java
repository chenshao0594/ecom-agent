package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

import static cn.ecom.pilot.Store.conflict;
import static cn.ecom.pilot.ActionGateway.*;

/** Fixed-origin purchase integration. Credentials and the base URL never come from an action request. */
final class ErpOrders {
    private final TikTokShop shops;
    private final HttpClient http;
    private final ObjectMapper json;
    ErpOrders(TikTokShop shops,HttpClient http,ObjectMapper json) {
        this.shops=shops;this.http=http;this.json=json;
    }
    record Profile(String account,String origin,String token,String binding) {
        @Override public String toString() { return "ErpProfile[redacted]"; }
    }
    static Profile profile(JsonNode config) {
        if (!config.path("enabled").isBoolean() || !config.get("enabled").booleanValue()) throw conflict("未启用 ERP 采购");
        String account=field(config,"accountId"),token=field(config,"token");
        URI uri;
        try { uri=URI.create(field(config,"origin")); } catch (IllegalArgumentException invalid) {throw conflict("请配置 ERP HTTPS 地址");}
        if (!account.matches("[a-zA-Z0-9_-]{1,64}") || !"https".equals(uri.getScheme()) || uri.getHost()==null
                || uri.getRawUserInfo()!=null || !uri.getRawPath().isEmpty() || uri.getRawQuery()!=null || uri.getRawFragment()!=null
                || !token.matches("[!-~]{1,4096}")) throw conflict("ERP 授权配置格式错误，地址只填 HTTPS 源站");
        return new Profile(account,uri.toString(),token,account+"@"+TikTokShop.digest(uri.toString()));
    }
    private Profile account(Target t) {
        if (t.mode()==Mode.DEMO) {
            var a=shops.account(t.tenant(),t.shop(),t.market(),"DEMO");
            return new Profile(a.remoteId(),a.origin().toString(),a.token(),a.remoteId());
        }
        return profile(shops.erpConfig(t.tenant(),t.shop()));
    }
    Observation read(Target t) {
        return exchange(t,null,null);
    }
    String submit(Target t,Map<String,String> desired,String operation) {
        return exchange(t,desired,operation).reference();
    }
    private Observation exchange(Target t,Map<String,String> desired,String operation) {
        var p=account(t);
        if (!p.binding.equals(t.account()) || !t.object().matches("[A-Za-z0-9][A-Za-z0-9_-]{0,79}"))
            throw conflict("ERP 接收账号或采购单号已变更");
        var req=HttpRequest.newBuilder(URI.create(p.origin+"/v1/purchase-orders/"+t.object()))
                .timeout(Duration.ofSeconds(10)).header("Authorization","Bearer "+p.token)
                .header("X-ERP-Account",p.account).header("Accept","application/json");
        try {
            if (operation==null) req.GET();
            else {
                var order=new TreeMap<String,String>();
                for (String k:List.of("supplier","sellerSku","quantity","unitPrice","total","currency","validUntil"))
                    order.put(k,Objects.requireNonNull(desired.get(k)));
                String payload=json.writeValueAsString(Map.of("accountId",p.account,"orderId",t.object(),"operationId",operation,"order",order));
                req.header("Idempotency-Key",operation).header("Content-Type","application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload));
            }
            var res=http.send(req.build(),HttpResponse.BodyHandlers.ofString());
            if (res.statusCode()!=200 || res.body().length()>65536) throw conflict("ERP 未返回有效回执");
            var reply=json.readTree(res.body());
            var data=reply.path("data");
            if (reply.path("code").asInt(-1)!=0 || !p.account.equals(field(data,"accountId")) || !t.object().equals(field(data,"orderId")))
                throw conflict("ERP 回执标识不一致");
            String ref=field(reply,"request_id");
            if (ref.length()>160 || operation!=null && !operation.equals(field(data,"operationId"))) throw conflict("ERP 操作号不一致");
            var values=new TreeMap<String,String>();
            values.put("status",field(data,"status"));
            for (String k:List.of("supplier","sku","quantity","unitPrice","currency","total","operationId","receipt")) {
                if (data.hasNonNull(k)) {
                    String v=field(data,k);
                    values.put(k,Set.of("unitPrice","total").contains(k)?money(v):v);
                }
            }
            return new Observation(values,ref);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); throw conflict("ERP 连接中断");
        } catch (IOException e) { throw conflict("ERP 暂时无法连接或回执无效"); }
    }
}
