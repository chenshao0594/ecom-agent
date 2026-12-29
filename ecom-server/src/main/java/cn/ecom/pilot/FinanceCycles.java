package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.math.BigDecimal;
import java.security.Principal;
import java.time.*;
import java.util.*;
import static cn.ecom.pilot.Store.*;
import static cn.ecom.pilot.ActionGateway.field;

@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/tiktok/{connection}/cycles")
class FinanceCycles {
    private final Store s;
    private final PlatformSync sync;
    private final TikTokShop client;
    FinanceCycles(Store s,PlatformSync sync,TikTokShop client) {
        this.s=s;this.sync=sync;this.client=client;
    }
    record Binding(String tenant,String shop,String connection,String market,String mode,String remote,String owner) {}
    record Statement(String id,LocalDate day,String status,String payment,String currency,BigDecimal net) {}
    record Payment(String id,LocalDate day,String status,String currency,BigDecimal paid,String originalCurrency,BigDecimal original) {}
    record Cycle(LocalDate start,LocalDate end,List<Statement> statements,List<Payment> payments) {}
    private static final TypeReference<Cycle> CYCLE=new TypeReference<>(){};
    Binding binding(String shop,String connection,String actor) {
        s.checkShop(actor,shop);
        var c=sync.connection(shop,connection);
        if (!s.rbac.has(s.tenant(),actor,"ecom:sync:run")) throw s.denied(s.tenant(),actor,shop,"缺少执行同步权限");
        if (!sync.allowed(c,actor) || !s.rbac.has(s.tenant(),actor,"ecom:sync:payout") || !s.rbac.has(s.tenant(),actor,"ecom:sync:query"))
            throw conflict("授权已变化，暂停读取账期");
        return new Binding(s.tenant(),shop,connection,(String)c.get("market"),(String)c.get("source_mode"),
                (String)c.get("remote_id"),(String)c.get("owner_login"));
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:payout')")
    @GetMapping Object history(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                               Principal user,@RequestParam(required=false) String id) {
        return s.feature(tenant,user.getName(),shop,false,"diagnosis",()->{
            s.checkShop(user.getName(),shop);
            sync.connection(shop,connection);
            var history=s.db.queryForList("""
                select id,begins,ends,actor,revision,checked_at from finance_cycle
                where tenant=? and connection_id=? order by checked_at desc limit 100""",tenant,connection);
            if (history.isEmpty()) return Map.of("history",history);
            var row=s.one("select id,payload,requests from finance_cycle where tenant=? and connection_id=? and id=?",
                    tenant,connection,id==null?history.getFirst().get("id"):id);
            return Map.of("history",history,"id",row.get("id"),"cycle",s.decode(row.get("payload"),CYCLE),
                    "requests",s.decode(row.get("requests"),new TypeReference<List<String>>(){}));
        });
    }
    static BigDecimal amount(JsonNode item,String key) {
        String value=field(item,key);
        if (!value.matches("-?[0-9]{1,10}(\\.[0-9]{1,6})?")) throw conflict("平台金额缺失或精度异常");
        return new BigDecimal(value).stripTrailingZeros();
    }
    private static String currency(JsonNode item) {
        String name=field(item,"currency");
        try { return Currency.getInstance(name).getCurrencyCode(); }
        catch (IllegalArgumentException invalid) {throw conflict("平台币种无效");}
    }
    static String identifier(String id) {
        if (!id.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,100}")) throw conflict("财务编号格式无效");
        return id;
    }
    private static long epoch(LocalDate d) { return d.atStartOfDay(ZoneOffset.UTC).toEpochSecond(); }
    static LocalDate day(JsonNode item,String key,LocalDate start,LocalDate end) {
        long seconds=item.path(key).asLong(-1);
        if (seconds<epoch(start)||seconds>=epoch(end.plusDays(1))) throw conflict("平台返回了账期范围外的记录");
        return Instant.ofEpochSecond(seconds).atZone(ZoneOffset.UTC).toLocalDate();
    }
    static Statement statement(JsonNode row,LocalDate start,LocalDate end) {
        String payment=row.path("payment_id").asText("");
        return new Statement(identifier(field(row,"id")),day(row,"statement_time",start,end),field(row,"payment_status"),
                payment.isBlank()?null:identifier(payment),currency(row),amount(row,"settlement_amount"));
    }
    static Payment payment(JsonNode item,LocalDate start,LocalDate end) {
        String status=field(item,"status");
        var paid=item.path("amount");
        var original=item.path("settlement_amount");
        if ("PAID".equals(status) && !paid.isObject()) throw conflict("已打款记录缺少实际金额");
        return new Payment(identifier(field(item,"id")),day(item,"create_time",start,end),status,
                paid.isObject()?currency(paid):null,paid.isObject()?amount(paid,"value"):null,
                original.isObject()?currency(original):null,original.isObject()?amount(original,"value"):null);
    }
    private List<JsonNode> pages(Binding b,String actor,LocalDate start,LocalDate end,List<String> requests,
                                 String path,String list,String time,Runnable active) {
        var args=new TreeMap<String,String>();
        args.put("page_size","DEMO".equals(b.mode)?"1":"100");args.put("sort_field",time);args.put("sort_order","ASC");
        args.put(time+"_ge",Long.toString(epoch(start)));args.put(time+"_lt",Long.toString(epoch(end.plusDays(1))));
        var seen=new HashSet<String>();
        var rows=new TreeMap<String,JsonNode>();
        while (true) {
            var current=s.feature(b.tenant,actor,b.shop,true,"diagnosis",()->{active.run();return binding(b.shop,b.connection,actor);});
            if (!b.equals(current)) throw conflict("读取中途授权变更");
            var account=client.account(b.tenant,b.shop,b.market,b.mode);
            if (!account.remoteId().equals(b.remote)) throw conflict("授权店铺不匹配");
            args.put("shop_cipher",client.authorize(account,b.market));
            var reply=client.call(account,path,args,null);
            requests.add(reply.request());
            var items=reply.data().path(list);
            if (!items.isArray()) throw conflict("财务分页缺少列表");
            for (var r:items)
                if (rows.put(identifier(field(r,"id")),r)!=null || rows.size()>1000) throw conflict("财务明细重复或超限");
            var next=reply.data().path("next_page_token");
            if (next.isMissingNode() || next.isNull() || next.isTextual() && next.asText().isBlank()) return List.copyOf(rows.values());
            if (!next.isTextual() || next.asText().length()>4000 || !seen.add(next.asText()) || seen.size()>=10 || items.isEmpty())
                throw conflict("财务分页异常或超过十页，请缩短日期范围");
            args.put("page_token",next.asText());
        }
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:payout')")
    @PostMapping Object pull(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                            @RequestParam LocalDate start,@RequestParam LocalDate end,
                            @RequestParam(defaultValue="false") boolean includePayments,Principal user) {
        return Map.of("id",fetch(tenant,shop,connection,user.getName(),start,end,includePayments,()->{}));
    }
    String fetch(String tenant,String shop,String connection,String actor,LocalDate start,LocalDate end,
                 boolean includePayments,Runnable active) {
        if (start.isBefore(LocalDate.of(1970,1,1)) || end.isBefore(start) || !end.isBefore(LocalDate.now(ZoneOffset.UTC))
                || end.toEpochDay()-start.toEpochDay()>=31) throw bad("只可读取 UTC 已结束的连续 1 至 31 天");
        var b=s.feature(tenant,actor,shop,true,"diagnosis",()->binding(shop,connection,actor));
        var requests=new ArrayList<String>();
        Cycle cycle;
        try {
            var statements=pages(b,actor,start,end,requests,"/finance/202309/statements","statements","statement_time",active)
                    .stream().map(r->statement(r,start,end)).toList();
            var payments=includePayments?pages(b,actor,start,end,requests,"/finance/202605/payments","payments","create_time",active)
                    .stream().map(r->payment(r,start,end)).toList():null;
            cycle=new Cycle(start,end,statements,payments);
        } catch (TikTokShop.Failure failure) {throw conflict("账期读取失败，请检查店铺财务授权、限流和日期范围");}
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            active.run();
            if (!b.equals(binding(shop,connection,actor))) throw conflict("财务授权变化，未保存账期");
            var past=s.db.queryForList("""
                select id,revision,payload from finance_cycle where tenant=? and connection_id=? and begins=? and ends=?
                order by revision desc limit 1""",tenant,connection,start,end);
            String payload=s.encode(cycle);
            if (!past.isEmpty() && payload.equals(past.getFirst().get("payload"))) return (String)past.getFirst().get("id");
            String id=id();
            s.db.update("""
                insert into finance_cycle(tenant,connection_id,id,begins,ends,actor,revision,payload,requests)
                values(?,?,?,?,?,?,?,?,?)""",tenant,connection,id,start,end,actor,past.isEmpty()?1:(int)past.getFirst().get("revision")+1,
                    payload,s.encode(requests));
            return id;
        });
    }
}
