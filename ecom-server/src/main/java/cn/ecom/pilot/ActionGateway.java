package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import static cn.ecom.pilot.Store.*;

@Component
class ActionGateway {
    enum Kind { PUBLISH, PRICE, AD_BUDGET, PURCHASE, CREATE_DRAFT }
    enum Mode { DEMO, LIVE, DOCUMENT }
    record Target(String tenant,String shop,String market,Kind kind,Mode mode,String account,String object,String sku) {}
    record Observation(Map<String,String> values,String reference) {}
    private final TikTokShop shops;
    private final ObjectMapper json;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ErpOrders erp;
    ActionGateway(TikTokShop shops,ObjectMapper json) {
        this.shops=shops; this.json=json; this.erp=new ErpOrders(shops,http,json);
    }

    Map<Kind,List<Mode>> modes(String tenant,String shop,boolean purchase) {
        var config=shops.writeConfig(tenant,shop);
        boolean demo=shops.modes(tenant,shop).contains("DEMO");
        var result=new EnumMap<Kind,List<Mode>>(Kind.class);
        for (Kind kind:Kind.values()) {
            if (kind==Kind.PURCHASE && !purchase) continue;
            var modes=new ArrayList<Mode>();
            if (demo) modes.add(Mode.DEMO);
            if (kind==Kind.PURCHASE) {
                modes.add(Mode.DOCUMENT);
                if (shops.erpConfig(tenant,shop).path("enabled").asBoolean()) modes.add(Mode.LIVE);
            }
            else if (permitted(config,kind) && (kind!=Kind.PRICE || "LOCAL".equals(config.path("sellerType").asText()))) modes.add(Mode.LIVE);
            result.put(kind,modes);
        }
        return result;
    }
    private boolean permitted(JsonNode config,Kind kind) {
        for (var item:config.path("actions")) if (kind.name().equals(item.asText())) return true;
        return false;
    }
    private JsonNode stableTerms(JsonNode node) {
        if (node.isArray()) {
            var array=json.createArrayNode();
            node.forEach(item->array.add(stableTerms(item)));
            return array;
        }
        if (!node.isObject()) return node;
        var keys=new TreeSet<String>();
        node.fieldNames().forEachRemaining(keys::add);
        if (node.hasNonNull("uri")) keys.removeAll(Set.of("urls","thumb_urls"));
        var object=json.createObjectNode();
        keys.forEach(k->object.set(k,stableTerms(node.get(k))));
        return object;
    }
    Target target(String tenant,String shop,String market,Kind kind,Mode mode,String object,String sku) {
        String account;
        if (mode==Mode.DOCUMENT && kind==Kind.PURCHASE) account=tenant+"/"+shop;
        else if (mode==Mode.LIVE && kind==Kind.PURCHASE) account=ErpOrders.profile(shops.erpConfig(tenant,shop)).binding();
        else if (mode==Mode.DEMO) {
            if (!shops.modes(tenant,shop).contains("DEMO")) throw conflict("此环境未启用平台演示");
            var demo=shops.account(tenant,shop,market,"DEMO");
            account=kind==Kind.AD_BUDGET?"A"+demo.remoteId():demo.remoteId();
        } else {
            var cfg=shops.writeConfig(tenant,shop);
            if (mode!=Mode.LIVE || kind==Kind.PURCHASE || !permitted(cfg,kind)) throw conflict("该店铺尚未授权此操作");
            if (kind==Kind.PRICE && !"LOCAL".equals(cfg.path("sellerType").asText())) throw conflict("正式调价需配置本土卖家价格口径");
            account=field(cfg,kind==Kind.AD_BUDGET?"advertiserId":"shopId");
        }
        return new Target(tenant,shop,market,kind,mode,account,object,sku);
    }
    void assertBinding(Target t) {
        if (!t.equals(target(t.tenant,t.shop,t.market,t.kind,t.mode,t.object,t.sku))) throw conflict("当前授权账号与审批账号不一致");
    }
    private TikTokShop.Account seller(Target t) {
        var a=t.mode==Mode.DEMO?shops.account(t.tenant,t.shop,t.market,"DEMO"):shops.sellerWriteAccount(shops.writeConfig(t.tenant,t.shop));
        if (!a.remoteId().equals(t.account)) throw conflict("卖家账号已更换");
        return a;
    }
    Observation read(Target t) {
        assertBinding(t);
        if (t.mode==Mode.DOCUMENT) return new Observation(Map.of("status","UNISSUED"),"采购签发登记");
        if (t.kind==Kind.AD_BUDGET) return campaign(t);
        if (t.kind==Kind.PURCHASE) return erp.read(t);
        var a=seller(t);
        String cipher=shops.authorize(a,t.market);
        if (t.kind==Kind.CREATE_DRAFT) return new Observation(Map.of("status","CREATE_AS_DRAFT","shopId",a.remoteId()),"已核验授权店铺");
        String productPath="/product/202309/products/"+t.object;
        var reply=shops.call(a,productPath,Map.of("shop_cipher",cipher),null);
        if (t.kind==Kind.PUBLISH && "DRAFT".equals(reply.data().path("status").asText()))
            reply=shops.call(a,productPath,Map.of("shop_cipher",cipher,"return_draft_version","true"),null);
        String references=reply.request();
        var product=reply.data();
        if (!t.object.equals(field(product,"id"))) throw conflict("平台返回了其他商品");
        var values=new TreeMap<String,String>();
        values.put("status",field(product,"status"));
        var sku=find(product.path("skus"),"id",t.sku);
        values.put("sellerSku",field(sku,"seller_sku"));
        if (t.kind==Kind.PRICE) {
            values.put("currency",field(sku.path("price"),"currency"));
            values.put("amount",money(field(sku.path("price"),"sale_price")));
        } else {
            values.put("title",product.path("title").asText());
            values.put("description",product.path("description").asText());
            values.put("images",Integer.toString(product.path("main_images").size()));
            values.put("categories",Integer.toString(product.path("category_chains").size()));
            values.put("changed",field(product,"update_time"));
            // Do not compare expiring image URLs. Bind stable image URIs and the listing terms visible at approval.
            var terms=json.createObjectNode();
            for (String k:List.of("category_chains","skus","product_attributes","package_weight","package_dimensions","certifications"))
                terms.set(k,stableTerms(product.path(k)));
            var media=terms.putArray("images");
            product.path("main_images").forEach(img->media.add(img.path("uri").asText(img.path("id").asText())));
            if ("DRAFT".equals(values.get("status"))) {
                var leaf=ListingRules.leaf(product);
                var base="/product/202309/categories/"+leaf+"/";
                var params=Map.of("shop_cipher",cipher,"category_version",ListingRules.tree(t.market));
                var rules=shops.call(a,base+"rules",params,null);
                var attrs=shops.call(a,base+"attributes",params,null);
                references+=" / "+rules.request()+" / "+attrs.request();
                var issues=ListingRules.check(product,attrs.data(),rules.data());
                boolean verify=t.mode==Mode.DEMO || shops.writeConfig(t.tenant,t.shop).path("certificateRegister").asBoolean();
                if (verify) {
                    var register=t.mode==Mode.DEMO?CertificateRegister.fixture(json,t):shops.certificates(t.tenant,t.shop);
                    values.put("verification",CertificateRegister.verify(register,t,product,leaf,issues,java.time.Instant.now()));
                } else values.put("verification","未启用资质名册，须人工核验");
                values.put("leafCategory",leaf);
                values.put("requiredChecks",issues.isEmpty()?"通过":String.join("、",issues));
                terms.set("rules",stableTerms(rules.data()));
                terms.set("attributes",stableTerms(attrs.data()));
                terms.set("size_chart",stableTerms(product.path("size_chart")));
            }
            values.put("terms",TikTokShop.digest(terms.toString()));
        }
        return new Observation(values,references);
    }

    void requireUpload(Target t) {
        if (t.kind!=Kind.CREATE_DRAFT) throw conflict("仅建稿可上传主图");
        if (t.mode==Mode.DEMO) return;
        for (var item:shops.writeConfig(t.tenant,t.shop).path("actions"))
            if ("UPLOAD_IMAGE".equals(item.asText())) return;
        throw conflict("店铺未授权上传主图");
    }
    TikTokShop.Reply upload(Target t,DraftImage image) {
        requireUpload(t);
        assertBinding(t);
        var a=seller(t);
        shops.authorize(a,t.market);
        return shops.call(a,"/product/202309/images/upload",Map.of(),image);
    }
    String submit(Target t,Map<String,String> desired,String operationId) {
        assertBinding(t);
        if (t.mode==Mode.DOCUMENT) return "PO-"+t.object;
        if (t.kind==Kind.PURCHASE) return erp.submit(t,desired,operationId);
        if (t.kind==Kind.AD_BUDGET)
            return ads(t,"campaign/update/",Map.of(),Map.of("advertiser_id",t.account,"campaign_id",t.object,"budget",new BigDecimal(desired.get("amount")))).request();
        var a=seller(t);
        var params=Map.of("shop_cipher",shops.authorize(a,t.market));
        if (t.kind==Kind.CREATE_DRAFT) {
            var reply=shops.call(a,"/product/202309/products",params,draftBody(desired,operationId,t.market));
            String id=field(reply.data(),"product_id");
            if (!id.matches("[0-9]{1,40}")) throw conflict("未返回有效平台商品编号");
            return id+":"+reply.request();
        }
        String path="/product/202309/products/"+t.object;
        return switch (t.kind) {
            case PUBLISH -> shops.call(a,path+"/partial_edit",params,Map.of("save_mode","LISTING",
                    "title",desired.get("title"),"description",desired.get("description"))).request();
            case PRICE -> shops.call(a,path+"/prices/update",params,Map.of("skus",List.of(Map.of("id",t.sku,
                    "price",Map.of("amount",desired.get("amount"),"currency",desired.get("currency")))))).request();
            default -> throw new IllegalStateException();
        };
    }
    static Map<String,Object> draftBody(Map<String,String> d,String operation,String market) {
        var images=new ArrayList<Map<String,String>>();
        images.add(Map.of("uri",d.get("imageUri")));
        d.getOrDefault("gallery","").lines().forEach(uri->images.add(Map.of("uri",uri)));
        return Map.of("save_mode","AS_DRAFT","external_product_id",operation,"title",d.get("title"),"description",d.get("description"),
                "category_id",d.get("category"),"category_version",ListingRules.tree(market),
                "main_images",images,"skus",DraftVariants.items(d),
                "package_weight",Map.of("value",d.get("kilograms"),"unit","KILOGRAM"));
    }
    Observation readDraft(Target t,String receipt,Map<String,String> desired) {
        assertBinding(t);
        if (receipt==null) throw conflict("缺少草稿回执，请核对平台记录");
        String id=receipt.split(":",2)[0];
        if (!id.matches("[0-9]{1,40}")) throw conflict("草稿编号无效");
        var account=seller(t);
        var response=shops.call(account,"/product/202309/products/"+id,
                Map.of("shop_cipher",shops.authorize(account,t.market),"return_draft_version","true"),null);
        var product=response.data();
        if (!id.equals(field(product,"id"))) throw conflict("草稿商品不符");
        var fields=new TreeMap<String,String>();
        var sku=DraftVariants.read(product.path("skus"),desired,fields);
        fields.put("productId",id);fields.put("skuId",field(sku,"id"));
        fields.put("operationId",field(product,"external_product_id"));fields.put("status",field(product,"status"));
        fields.put("title",field(product,"title"));fields.put("sellerSku",field(sku,"seller_sku"));
        fields.put("description",field(product,"description"));
        var weight=product.path("package_weight");
        if (!"KILOGRAM".equals(field(weight,"unit"))) throw conflict("平台草稿重量单位与申请不符");
        fields.put("kilograms",money(field(weight,"value")));
        fields.put("category",ListingRules.leaf(product));
        readImages(product.path("main_images"),fields);
        fields.put("currency",field(sku.path("price"),"currency"));fields.put("amount",money(field(sku.path("price"),"sale_price")));
        return new Observation(fields,response.request());
    }
    static void readImages(JsonNode images,Map<String,String> fields) {
        if (!images.isArray() || images.isEmpty() || images.size()>9) throw conflict("草稿图集数量异常");
        var uris=new ArrayList<String>();
        for (var image:images) {
            String uri=field(image,"uri");
            if (!uri.matches("[a-zA-Z0-9_./~-]{1,500}") || uris.contains(uri)) throw conflict("草稿图集无效或重复");
            uris.add(uri);
        }
        fields.put("imageUri",uris.removeFirst());
        if (!uris.isEmpty()) fields.put("gallery",String.join("\n",uris));
    }
    private Observation campaign(Target t) {
        var account=ads(t,"advertiser/info/",Map.of("advertiser_ids",json.valueToTree(List.of(t.account)).toString(),
                "fields","[\"advertiser_id\",\"currency\"]"),null);
        String currency=field(find(account.data().path("list"),"advertiser_id",t.account),"currency");
        var reply=ads(t,"campaign/get/",Map.of("advertiser_id",t.account,
                "filtering",json.valueToTree(Map.of("campaign_ids",List.of(t.object))).toString(),
                "fields","[\"advertiser_id\",\"campaign_id\",\"budget_mode\",\"budget\"]"),null);
        var campaign=find(reply.data().path("list"),"campaign_id",t.object);
        if (!t.account.equals(field(campaign,"advertiser_id"))) throw conflict("广告活动不属于绑定账号");
        return new Observation(Map.of("budgetMode",field(campaign,"budget_mode"),"currency",currency,
                "amount",money(field(campaign,"budget"))),reply.request());
    }
    private TikTokShop.Reply ads(Target t,String path,Map<String,String> params,Object body) {
        String token, origin;
        if (t.mode==Mode.DEMO) {
            var a=shops.account(t.tenant,t.shop,t.market,"DEMO"); token=a.token(); origin=a.origin().toString();
        } else {
            var cfg=shops.writeConfig(t.tenant,t.shop);
            if (!t.account.equals(field(cfg,"advertiserId")) || !permitted(cfg,Kind.AD_BUDGET)) throw conflict("广告授权已变更");
            token=field(cfg,"adsAccessToken"); origin="https://business-api.tiktok.com";
        }
        return requestAds(token,origin,path,params,body);
    }
    TikTokShop.Reply report(String tenant,String shop,String market,boolean demo,String remote,String advertiser,boolean info,Map<String,String> params) {
        String token,origin;
        if (demo) {
            var account=shops.account(tenant,shop,market,"DEMO");
            if (!remote.equals(account.remoteId()) || !advertiser.equals("A"+remote)) throw conflict("演示账号已变更");
            token=account.token(); origin=account.origin().toString();
        } else {
            var cfg=shops.adsConfig(tenant,shop);
            if (!remote.equals(field(cfg,"shopId")) || !advertiser.equals(field(cfg,"advertiserId"))) throw conflict("广告日报授权已变更");
            token=field(cfg,"adsAccessToken");origin="https://business-api.tiktok.com";
        }
        return requestAds(token,origin,info?"advertiser/info/":"report/integrated/get/",params,null);
    }
    private TikTokShop.Reply requestAds(String token,String origin,String path,Map<String,String> params,Object body) {
        var query=new StringJoiner("&");
        params.forEach((k,v)->query.add(k+"="+URLEncoder.encode(v,StandardCharsets.UTF_8)));
        var req=HttpRequest.newBuilder(URI.create(origin+"/open_api/v1.3/"+path+(params.isEmpty()?"":"?"+query)))
                .timeout(Duration.ofSeconds(12)).header("Access-Token",token).header("Content-Type","application/json");
        try {
            var request=body==null?req.GET().build():req.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
            var reply=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try (var stream=reply.body()) {
                if (reply.statusCode()!=200) throw conflict("广告平台 HTTP "+reply.statusCode());
                byte[] bytes=stream.readNBytes(1024*1024+1);
                if (bytes.length>1024*1024) throw conflict("广告平台响应过大");
                var root=json.readTree(bytes);
                if (root==null || !root.path("code").isIntegralNumber() || root.path("code").asLong()!=0)
                    throw conflict("广告平台未确认请求");
                String ref=field(root,"request_id");
                if (ref.length()>180) throw conflict("广告平台回执编号无效");
                return new TikTokShop.Reply(root.path("data"),ref);
            }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw conflict("广告平台请求中断"); }
        catch (IOException e) { throw conflict("广告平台响应不可用"); }
    }
    static String field(JsonNode node,String key) {
        var n=node.path(key);
        if (!n.isValueNode() || n.isNull() || n.asText().isBlank()) throw conflict("缺少平台字段 "+key);
        return n.asText();
    }
    static String money(String value) {
        try { return new BigDecimal(value).stripTrailingZeros().toPlainString(); }
        catch (NumberFormatException e) { throw conflict("金额格式无效"); }
    }
    private JsonNode find(JsonNode rows,String key,String id) {
        for (var row:rows) if (id.equals(row.path(key).asText())) return row;
        throw conflict("授权账号下未找到指定的目标对象");
    }
}
