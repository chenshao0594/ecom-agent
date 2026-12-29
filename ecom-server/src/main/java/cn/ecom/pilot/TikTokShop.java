package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.math.BigDecimal;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;

/** Read synchronisation and approved actions use separate seller credentials. */
@Component
class TikTokShop {
    private static final String SHOPS="/authorization/202309/shops", ORDERS="/order/202309/orders/search";
    private static final String PRODUCTS="/product/202309/products/search", STOCK="/product/202309/inventory/search";
    private static final int MAX_BODY=12*1024*1024;
    record Account(String remoteId,String appKey,String secret,String token,URI origin,boolean demo) {
        @Override public String toString() { return remoteId; }
    }
    record Order(String id,long updated,LocalDate day,String state,String currency,BigDecimal amount,List<Map<String,String>> items) {}
    record Stock(String product,String sku,String warehouse,String sellerSku,long available,Long committed) {}
    record Page(String next,List<Order> orders,List<Stock> stocks,String requests,long windowFrom,Set<String> productIds) {}
    record Cursor(long from,long to,String token,long seen,Long expected) {
        Cursor(long from,long to,String token) { this(from,to,token,0,null); }
    }
    // Progress counters must never make the same platform page look new.
    static String cursorKey(ObjectMapper json,String raw) {
        if (raw==null || !raw.startsWith("{")) return digest(Objects.toString(raw,""));
        try {
            var c=json.readValue(raw,Cursor.class);
            var key=json.createObjectNode().put("from",c.from).put("to",c.to).put("token",c.token);
            return digest(key.toString());
        } catch (IOException e) { throw invalid("分页游标无法解析，请重新同步"); }
    }
    record Reply(JsonNode data,String request) {}
    static class Failure extends RuntimeException {
        final boolean retry; final long waitSeconds;
        Failure(String message,boolean retry,long waitSeconds) { super(message); this.retry=retry; this.waitSeconds=waitSeconds; }
    }
    private final ObjectMapper json;
    private final Path accounts;
    private final SellerOAuth oauth;
    private final String demoKey;
    private final URI demoOrigin;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    TikTokShop(ObjectMapper json,SellerOAuth oauth,@Value("${ecom.tiktok.accounts:.local/tiktok}") String accounts,
               @Value("${ecom.tiktok.demo-secret:}") String demoKey,@Value("${ecom.tiktok.demo-url:http://tiktok-demo:8090}") String demoOrigin) {
        this.json=json; this.accounts=Path.of(accounts); this.demoKey=demoKey; this.demoOrigin=URI.create(demoOrigin);
        this.oauth=oauth;
    }
    private Path accountPath(String tenant,String shop) {
        if (!tenant.matches("[a-zA-Z0-9_-]{1,64}") || !shop.matches("[a-zA-Z0-9_-]{1,64}")) throw invalid("店铺编号无效");
        return accounts.resolve(tenant).resolve(shop+".json");
    }
    JsonNode writeConfig(String tenant,String shop) {
        return config(tenant,shop,".writes.json");
    }
    JsonNode certificates(String tenant,String shop) {
        return config(tenant,shop,".certificates.json");
    }
    JsonNode warehouse(String tenant,String shop) {
        return config(tenant,shop,".warehouse.json");
    }
    JsonNode erpConfig(String tenant,String shop) {
        return config(tenant,shop,".erp.json");
    }
    JsonNode adsConfig(String tenant,String shop) {
        return config(tenant,shop,".ads.json");
    }
    private JsonNode config(String tenant,String shop,String suffix) {
        Path path=accountPath(tenant,shop).resolveSibling(shop+suffix);
        if (!Files.isRegularFile(path)) return json.createObjectNode();
        try (var input=Files.newInputStream(path)) {
            var data=json.readTree(input);
            if (data==null || !data.isObject()) throw Store.conflict("店铺操作授权文件格式无效");
            return data;
        } catch (IOException e) { throw Store.conflict("店铺操作授权文件不可读"); }
    }
    Account sellerWriteAccount(JsonNode config) {
        return new Account(required(config,"shopId",80),required(config,"appKey",200),required(config,"appSecret",2048),
                required(config,"accessToken",8192),URI.create("https://open-api.tiktokglobalshop.com"),false);
    }
    List<String> modes(String tenant,String shop) {
        var result=new ArrayList<String>();
        if (!demoKey.isBlank()) result.add("DEMO");
        if (oauth.configured(tenant,shop) || Files.isRegularFile(accountPath(tenant,shop))) result.add("LIVE");
        return result;
    }
    Account account(String tenant,String shop,String market,String mode) {
        if ("DEMO".equals(mode) && !demoKey.isBlank()) {
            String id="D"+digest(tenant+"/"+shop).substring(0,24), identity=id+"."+market;
            return new Account(id,"demo-app",demoKey,identity+"."+hmac(demoKey,identity),demoOrigin,true);
        }
        if (!"LIVE".equals(mode)) throw invalid("此环境未启用该来源");
        if (oauth.configured(tenant,shop)) return oauth.account(tenant,shop,market);
        try (var input=Files.newInputStream(accountPath(tenant,shop))) {
            var data=json.readTree(input);
            if (data==null || !data.isObject()) throw invalid("店铺授权文件须为 JSON 对象");
            return new Account(required(data,"shopId",80),required(data,"appKey",200),required(data,"appSecret",2048),
                    required(data,"accessToken",8192),URI.create("https://open-api.tiktokglobalshop.com"),false);
        } catch (IOException e) { throw invalid("请在服务端配置本企业、店铺的卖家授权文件"); }
    }
    String authorize(Account account,String market) {
        var shops=array(call(account,SHOPS,Map.of(),null).data,"shops");
        for (var sh:shops) if (account.remoteId.equals(sh.path("id").asText()) && market.equals(sh.path("region").asText()))
            return required(sh,"cipher",500);
        throw invalid("授权店铺或站点与连接记录不匹配");
    }
    Page fetch(Account account,String cipher,String phase,String cursor,long since,long until,ZoneId zone) {
        try {
            boolean orders=phase.equals("ORDERS");
            Cursor c=cursor==null?new Cursor(orders?since:0,orders?Math.min(until,since+7*86400):until,""):json.readValue(cursor,Cursor.class);
            var params=new TreeMap<String,String>(); params.put("shop_cipher",cipher);
            params.put("page_size",account.demo?"2":"100");
            if (!c.token.isEmpty()) params.put("page_token",c.token);
            if (orders) {
                params.put("sort_field","update_time"); params.put("sort_order","ASC");
                var reply=call(account,ORDERS,params,Map.of("update_time_ge",c.from,"update_time_lt",c.to));
                var result=new ArrayList<Order>();
                var unique=new HashSet<String>();
                for (var o:array(reply.data,"orders")) {
                    var row=order(o,zone);
                    if (row.updated<c.from || row.updated>=c.to) throw invalid("平台订单更新时间超出查询范围");
                    if (!unique.add(row.id)) throw invalid("订单分页中存在重复编号");
                    result.add(row);
                }
                String next=next(reply.data,c,until,true,result.size());
                return new Page(next,result,List.of(),reply.request,c.from,Set.of());
            }
            var products=call(account,PRODUCTS,params,Map.of("create_time_ge",c.from,"create_time_le",c.to,"include_live_quick_products",true));
            if (integer(products.data,"total_count") > 10000) {
                if (!c.token.isEmpty()) throw invalid("商品分页总数已变化，请重新同步");
                if (c.from>=c.to) throw invalid("单秒商品数超出平台可分页窗口，请拆分商品范围");
                return new Page(encode(new Cursor(c.from,c.from+(c.to-c.from)/2,"")),List.of(),List.of(),products.request,c.from,Set.of());
            }
            var ids=new LinkedHashSet<String>();
            for (var product:array(products.data,"products"))
                if (!ids.add(required(product,"id",80))) throw invalid("商品分页中存在重复编号");
            String next=next(products.data,c,until,false,ids.size());
            var items=new ArrayList<Stock>(); String requests=products.request;
            if (!ids.isEmpty()) {
                var inventory=call(account,STOCK,Map.of("shop_cipher",cipher),Map.of("product_ids",ids));
                requests+=" / "+inventory.request;
                var received=new HashSet<String>();
                for (var product:array(inventory.data,"inventory")) {
                    String id=required(product,"product_id",80);
                    if (!ids.contains(id) || !received.add(id)) throw invalid("库存返回商品与请求不一致");
                    for (var sku:array(product,"skus")) for (var warehouse:array(sku,"warehouse_inventory")) {
                        items.add(new Stock(id,required(sku,"id",80),required(warehouse,"warehouse_id",80),
                                optional(sku,"seller_sku",200),integer(warehouse,"available_quantity"),
                                warehouse.hasNonNull("committed_quantity")?integer(warehouse,"committed_quantity"):null));
                    }
                }
                if (!received.equals(ids)) throw invalid("部分商品缺少库存响应，已保留上次完整库存");
            }
            return new Page(next,List.of(),items,requests,c.from,ids);
        } catch (IOException e) { throw invalid("本地分页记录无法解析，请重新同步"); }
    }
    private String next(JsonNode data,Cursor c,long until,boolean orders,int count) {
        String token=optional(data,"next_page_token",4000);
        long expected=integer(data,"total_count"),seen=c.seen+count;
        if (!c.token.isEmpty() && !Objects.equals(c.expected,expected) || seen>expected
                || token.isEmpty() && seen!=expected || !token.isEmpty() && (count==0 || seen==expected || token.isBlank()))
            throw invalid("平台分页数量不完整或已变化，请重新同步");
        if (!token.isEmpty()) return encode(new Cursor(c.from,c.to,token,seen,expected));
        if (c.to>=until) return null;
        long from=orders?c.to:c.to+1;
        return encode(new Cursor(from,orders?Math.min(until,from+7*86400):until,""));
    }
    private Order order(JsonNode o,ZoneId zone) {
        var payment=o.path("payment");
        String currency=optional(payment,"currency",3);
        if (!currency.isEmpty()) try { Currency.getInstance(currency); } catch (IllegalArgumentException e) { throw invalid("订单币种无效"); }
        BigDecimal amount=null;
        if (payment.hasNonNull("total_amount")) {
            try { amount=new BigDecimal(payment.get("total_amount").asText()); }
            catch (NumberFormatException e) { throw invalid("订单金额格式无效"); }
            if (amount.scale()>6 || amount.precision()-amount.scale()>16 || amount.signum()<0) throw invalid("订单金额超出范围");
        }
        var lines=new TreeMap<String,Map<String,String>>();
        for (var line:array(o,"line_items")) {
            String id=required(line,"id",80);
            var fields=new TreeMap<String,String>();
            for (String key:List.of("id","product_id","sku_id","seller_sku","sale_price","display_status"))
                if (line.hasNonNull(key)) fields.put(key,optional(line,key,250));
            if (lines.put(id,fields)!=null) throw invalid("订单包含重复的平台明细编号");
        }
        long created=integer(o,"create_time"),updated=integer(o,"update_time");
        if (created<=0 || updated<created || updated>253402300799L) throw invalid("订单时间无效");
        return new Order(required(o,"id",80),updated,Instant.ofEpochSecond(created).atZone(zone).toLocalDate(),
                required(o,"status",64),currency.isEmpty()?null:currency,amount,new ArrayList<>(lines.values()));
    }
    record Settlement(String request,String currency,BigDecimal revenue,BigDecimal fees,BigDecimal shipping,
                      BigDecimal net,List<String> statements) {}
    Settlement settlement(Account a,String cipher,String order) {
        return settlement(a,cipher,order,false);
    }
    Settlement settlement(Account a,String cipher,String order,boolean followUp) {
        if (!order.matches("[A-Za-z0-9_-]{1,80}")) throw invalid("平台订单号格式异常");
        var params=a.demo && followUp ? Map.of("shop_cipher",cipher,"demo_revision","2") : Map.of("shop_cipher",cipher);
        var reply=call(a,"/finance/202501/orders/"+order+"/statement_transactions",params,null);
        return parseSettlement(order,reply);
    }
    static Settlement parseSettlement(String order,Reply reply) {
        var data=reply.data;
        if (!order.equals(data.path("order_id").asText())) throw invalid("平台结算响应订单不符");
        var transactions=data.path("sku_transactions");
        if (!transactions.isArray()) throw invalid("缺少 SKU 结算明细");
        var statements=new TreeSet<String>();
        for (var line:transactions) {
            var id=line.path("statement_id").asText("");
            if (id.length()>128) throw invalid("结算单号无效");
            if (!id.isBlank()) statements.add(id);
        }
        // No posted transactions is different from a posted settlement of zero.
        var currency=data.path("currency").asText("");
        if (!currency.isEmpty()) try { Currency.getInstance(currency); }
        catch (IllegalArgumentException ex) { throw invalid("结算币种无效"); }
        var net=financeAmount(data,"settlement_amount");
        var revenue=financeAmount(data,"revenue_amount");
        var fees=financeAmount(data,"fee_and_tax_amount");
        var shipping=financeAmount(data,"shipping_cost_amount");
        if (transactions.isEmpty() && net==null && revenue==null && fees==null && shipping==null)
            return new Settlement(reply.request,currency.isEmpty()?null:currency,null,null,null,null,List.of());
        if (currency.isEmpty() || net==null || transactions.isEmpty()) throw invalid("平台结算资料不完整");
        return new Settlement(reply.request,currency,revenue,fees,shipping,net,List.copyOf(statements));
    }
    private static BigDecimal financeAmount(JsonNode data,String field) {
        if (!data.hasNonNull(field)) return null;
        String value=data.get(field).asText();
        if (!value.matches("-?[0-9]{1,16}(\\.[0-9]{1,6})?")) throw invalid("平台结算金额格式异常");
        return new BigDecimal(value);
    }
    Reply call(Account a,String path,Map<String,String> params,Object body) {
        var query=new TreeMap<>(params); query.put("app_key",a.appKey); query.put("timestamp",Long.toString(Instant.now().getEpochSecond()));
        String raw=body==null || body instanceof DraftImage?"":encode(body);
        var base=new StringBuilder(path); query.forEach((k,v)->base.append(k).append(v)); base.append(raw);
        query.put("sign",hmac(a.secret,a.secret+base+a.secret));
        var qs=new StringJoiner("&");
        query.forEach((k,v)->qs.add(k+"="+URLEncoder.encode(v,StandardCharsets.UTF_8).replace("+","%20")));
        var builder=HttpRequest.newBuilder(a.origin.resolve(path+"?"+qs)).timeout(Duration.ofSeconds(15))
                .header("x-tts-access-token",a.token);
        if (body instanceof DraftImage image) {
            String boundary="ecom"+UUID.randomUUID();
            var part=image.multipart(boundary);
            builder.header("Content-Type","multipart/form-data; boundary="+boundary).POST(HttpRequest.BodyPublishers.concat(
                    HttpRequest.BodyPublishers.ofString(part.prefix()),HttpRequest.BodyPublishers.ofByteArray(part.file()),
                    HttpRequest.BodyPublishers.ofString(part.suffix())));
        } else {
            builder.header("Content-Type","application/json");
            if (body!=null) builder.POST(HttpRequest.BodyPublishers.ofString(raw));
        }
        var request=builder.build();
        try {
            var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try (var stream=response.body()) {
                int status=response.statusCode();
                long delay=response.headers().firstValue("Retry-After").map(TikTokShop::delay).orElse(0L);
                if (status!=200) throw new Failure("平台 HTTP "+status,status==429 || status==408 || status>=500,delay);
                byte[] bytes=stream.readNBytes(MAX_BODY+1);
                if (bytes.length>MAX_BODY) throw invalid("单页响应超过限制");
                var root=json.readTree(bytes);
                if (root==null || !root.path("code").isIntegralNumber()) throw invalid("缺少平台结果码");
                long code=root.get("code").longValue(); String ref=required(root,"request_id",128);
                if (code!=0) throw new Failure("平台业务码 "+code+"，请求 "+ref,code==36009002,delay);
                if (!root.path("data").isObject()) throw invalid("平台响应缺少业务数据");
                return new Reply(root.get("data"),ref);
            }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new Failure("平台读取中断",true,0); }
        catch (IOException e) { throw new Failure("平台网络或响应读取失败",true,0); }
    }
    private static long delay(String value) {
        try { return Math.max(0,Long.parseLong(value)); }
        catch (NumberFormatException e) {
            try { return Math.max(0,Duration.between(Instant.now(),ZonedDateTime.parse(value,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).getSeconds()); }
            catch (DateTimeException ignored) { return 0; }
        }
    }
    private String encode(Object obj) { try { return json.writeValueAsString(obj); } catch (IOException e) { throw new IllegalStateException(e); } }
    private static JsonNode array(JsonNode obj,String key) {
        var rows=obj.path(key);
        if (rows.isMissingNode() && Set.of("orders","products").contains(key) && obj.path("total_count").isIntegralNumber() && obj.get("total_count").asLong()==0)
            return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        if (!rows.isArray()) throw invalid("平台响应缺少列表 "+key); return rows;
    }
    private static long integer(JsonNode obj,String key) {
        var n=obj.path(key);
        if (!n.isIntegralNumber() || !n.canConvertToLong() || n.longValue()<0) throw invalid("无效平台数量或时间 "+key);
        return n.longValue();
    }
    private static String required(JsonNode n,String key,int limit) {
        String text=optional(n,key,limit); if (text.isBlank()) throw invalid("缺少平台字段 "+key); return text;
    }
    private static String optional(JsonNode n,String key,int limit) {
        var v=n.path(key); if (v.isMissingNode() || v.isNull()) return "";
        String text=v.asText();
        if (!v.isValueNode() || text.length()>limit || text.chars().anyMatch(Character::isISOControl)) throw invalid("无效平台字段 "+key);
        return text;
    }
    private static Failure invalid(String message) { return new Failure(message,false,0); }
    static String digest(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
    private static String hmac(String secret,String text) {
        try {
            var mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
}
