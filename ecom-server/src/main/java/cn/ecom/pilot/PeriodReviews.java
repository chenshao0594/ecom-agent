package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import org.slf4j.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;

import java.math.*;
import java.security.Principal;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.TemporalAdjusters;
import java.util.*;

import static cn.ecom.pilot.Store.*;

@Service
class PeriodReviews {
    private static final Logger log=LoggerFactory.getLogger(PeriodReviews.class);
    private static final TypeReference<Map<String,Object>> BODY=new TypeReference<>(){};
    private static final TypeReference<Map<String,String>> DATA=new TypeReference<>(){};
    private final Store s;
    private final SalesLedger ledger;
    private final ShopPerformance performance;
    PeriodReviews(Store s,SalesLedger ledger,ShopPerformance performance) {
        this.s=s; this.ledger=ledger; this.performance=performance;
    }
    record Dates(LocalDate from,LocalDate to,LocalDate priorFrom,LocalDate priorTo) {}
    static Dates interval(String cadence,LocalDate end,LocalDate today) {
        if ("WEEK".equals(cadence)) {
            if (end==null) end=today.with(TemporalAdjusters.previous(DayOfWeek.SUNDAY));
            if (!end.isBefore(today) || end.getDayOfWeek()!=DayOfWeek.SUNDAY) throw bad("请选择已结束周的周日");
            return new Dates(end.minusDays(6),end,end.minusDays(13),end.minusWeeks(1));
        }
        if (!"MONTH".equals(cadence)) throw bad("请选择周报或月报");
        if (end==null) end=today.withDayOfMonth(1).minusDays(1);
        if (!end.isBefore(today) || end.getDayOfMonth()!=end.lengthOfMonth()) throw bad("请选择已结束月的最后一天");
        var first=end.withDayOfMonth(1);
        return new Dates(first,end,first.minusMonths(1),first.minusDays(1));
    }
    @Scheduled(fixedDelayString="${ecom.reviews-ms:900000}",initialDelayString="${ecom.initial-delay-ms:1500}")
    void scheduled() {
        for (var row:s.db.queryForList("select tenant,id from shop where enabled and daily_owner is not null")) {
            String tenant=(String)row.get("tenant"),shop=(String)row.get("id");
            try {
                s.scoped(tenant,()->{
                    s.lockWorkspace(tenant);
                    var sh=shop(shop);
                    String actor=(String)sh.get("daily_owner");
                    if (actor==null || !Boolean.TRUE.equals(sh.get("enabled")) || !s.entitled(tenant,"diagnosis")
                            || !s.hasShop(actor,shop) || !s.rbac.has(tenant,actor,"ecom:diagnosis:period")) return null;
                    var zone=ZoneId.of((String)sh.get("time_zone"));
                    for (String cadence:List.of("WEEK","MONTH")) {
                        var dates=interval(cadence,null,LocalDate.now(zone));
                        generate(shop,zone,cadence,dates,actor,Instant.now());
                    }
                    return null;
                });
            } catch (RuntimeException failure) { log.warn("店铺 {} / {} 周月复盘将在下一轮重试 ({})",tenant,shop,failure.getClass().getSimpleName()); }
        }
    }
    private Map<String,Object> shop(String shop) {
        return s.one("select time_zone,enabled,daily_owner from shop where tenant=? and id=?",s.tenant(),shop);
    }
    Object read(String shop,String actor,String cadence,LocalDate end,Integer revision,boolean refresh) {
        String tenant=s.tenant();
        if (refresh) s.lockWorkspace(tenant);
        s.checkShop(actor,shop);
        var sh=shop(shop);
        var zone=ZoneId.of((String)sh.get("time_zone"));
        var dates=interval(cadence,end,LocalDate.now(zone));
        if (refresh) {
            if (!Boolean.TRUE.equals(sh.get("enabled"))) throw conflict("店铺已停用");
            generate(shop,zone,cadence,dates,actor,Instant.now());
        }
        var history=s.db.queryForList("""
            select revision,known_at,actor from period_review where tenant=? and shop_id=? and cadence=? and end_on=?
            order by revision desc
            """,tenant,shop,cadence,dates.to);
        var data=new LinkedHashMap<String,Object>();
        data.put("dates",dates);
        data.put("history",history);
        if ("MONTH".equals(cadence)) data.put("dictionary",dictionary(shop));
        if (history.isEmpty()) return data;
        int selected=refresh || revision==null?(int)history.getFirst().get("revision"):revision;
        var item=s.one("""
            select payload,known_at from period_review where tenant=? and shop_id=? and cadence=? and end_on=? and revision=?
            """,tenant,shop,cadence,dates.to,selected);
        data.put("revision",selected);
        var report=s.decode(item.get("payload"),BODY);
        if (report.get("stock") instanceof Map<?,?> stock && !s.rbac.has(tenant,actor,"ecom:sync:query"))
            stock.remove("batches");
        if (!s.rbac.has(tenant,actor,"ecom:sync:query") || !s.rbac.has(tenant,actor,"ecom:sync:reviews")
                || !s.rbac.has(tenant,actor,"ecom:diagnosis:query")) report.remove("ratingArchives");
        data.put("report",report);
        return data;
    }
    void generate(String shop,ZoneId zone,String cadence,Dates dates,String actor,Instant asOf) {
        String tenant=s.tenant();
        var prev=s.db.queryForList("""
            select revision,payload from period_review where tenant=? and shop_id=? and cadence=? and end_on=?
            order by revision desc limit 1
            """,tenant,shop,cadence,dates.to);
        var body=new LinkedHashMap<String,Object>();
        body.put("zone",zone.getId());
        body.put("current",period(shop,dates.from,dates.to,asOf));
        body.put("previous",period(shop,dates.priorFrom,dates.priorTo,asOf));
        if ("WEEK".equals(cadence)) {
            // Use two whole, mature order cohorts. A seven-day window includes the order day.
            var mature=asOf.atZone(zone).toLocalDate().minusDays(7).with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY));
            var until=mature.isBefore(dates.to)?mature:dates.to;
            body.put("cohortEnd",until);
            body.put("returns",returns(shop,zone,until,asOf));
        } else {
            body.put("stock",closingStock(shop,zone,dates.to,asOf));
            body.put("ratingArchives",ReviewTrends.archives(s,shop,dates,asOf));
            var rules=dictionary(shop);
            body.put("dictionary",rules);
            var topics=feedback(shop,dates.to,asOf,rules.terms);
            body.put("feedback",topics);
            body.put("clusters",FeedbackClusters.suggest(topics,rules.terms,dates.to));
        }
        var json=s.encode(body);
        if (!prev.isEmpty() && s.decode(json,BODY).equals(s.decode(prev.getFirst().get("payload"),BODY))) return;
        int version=prev.isEmpty()?1:(int)prev.getFirst().get("revision")+1;
        s.db.update("""
            insert into period_review(tenant,shop_id,cadence,end_on,revision,actor,known_at,payload) values(?,?,?,?,?,?,?,?)
            """,tenant,shop,cadence,dates.to,version,actor,Timestamp.from(asOf),json);
        s.record(tenant,actor,shop+"/reviews/"+cadence,"生成经营复盘 "+dates.to+" v"+version);
    }
    private Object period(String shop,LocalDate from,LocalDate to,Instant asOf) {
        var sources=s.db.queryForList(SalesLedger.KNOWN_ORDERS+"""
            select currency,material_id,min(line) first_line,count(*) line_count from known
            where revision_rank=1 and business_date between ? and ? group by currency,material_id order by currency,material_id
            """,s.tenant(),shop,Timestamp.from(asOf),Timestamp.from(asOf),from,to);
        return Map.of("sales",ledger.metrics(shop,"",asOf,from,to),"performance",performance.calculate(s.tenant(),shop,from,to,asOf),
                "sources",sources);
    }
    private record Group(String sku,String currency,boolean prior) {}
    private static class Cohort {
        final Set<String> orders=new HashSet<>(),returns=new HashSet<>(),unknown=new HashSet<>();
        final Map<String,Set<String>> reasons=new TreeMap<>();
        final Map<String,Integer> evidence=new TreeMap<>();
    }
    List<Map<String,Object>> returns(String shop,ZoneId zone,LocalDate end,Instant asOf) {
        String tenant=s.tenant();
        var groups=new LinkedHashMap<Group,Cohort>();
        // Fix order membership from the latest known revision, then rewind each line to its own cutoff.
        var rows=s.db.queryForList(SalesLedger.KNOWN_ORDERS+"""
            select k.business_date as ordered,k.sku as product,k.currency as money,o.* from known k
            join order_revision o on o.tenant=k.tenant and o.shop_id=k.shop_id and o.order_id=k.order_id and o.line_id=k.line_id
            where k.revision_rank=1 and k.business_date between ? and ? and o.imported_at<=? and o.revision_at<=?
            order by k.sku,k.currency,k.order_id,k.line_id,o.revision_at desc
            """,tenant,shop,Timestamp.from(asOf),Timestamp.from(asOf),end.minusDays(13),end,Timestamp.from(asOf),Timestamp.from(asOf));
        var accepted=new HashSet<List<String>>();
        for (var row:rows) {
            var ordered=((java.sql.Date)row.get("ordered")).toLocalDate();
            var key=new Group((String)row.get("product"),(String)row.get("money"),ordered.isBefore(end.minusDays(6)));
            var cohort=groups.computeIfAbsent(key,k->new Cohort());
            String order=(String)row.get("order_id");
            var identity=List.of(order,(String)row.get("line_id"));
            cohort.orders.add(order);
            if (accepted.contains(identity)) continue;
            String line=s.encode(identity);
            var cutoff=ordered.plusDays(7).atStartOfDay(zone).toInstant();
            // MySQL DATETIME stores UTC without a zone. H2 returns java.sql.Timestamp here.
            Object raw=row.get("revision_at");
            Instant revised=raw instanceof LocalDateTime local?local.toInstant(ZoneOffset.UTC):((Timestamp)raw).toInstant();
            if (!revised.isBefore(cutoff)) {
                cohort.unknown.add(line);
                continue;
            }
            accepted.add(identity);
            var data=s.decode(row.get("data"),DATA);
            if (!key.sku.equals(row.get("sku")) || !key.currency.equals(row.get("currency"))
                    || !row.get("business_date").equals(row.get("ordered")) || data.getOrDefault("returned","").isBlank()) {
                cohort.unknown.add(line);
                continue;
            }
            cohort.unknown.remove(line);
            cohort.evidence.merge((String)row.get("material_id"),(int)row.get("line"),Math::min);
            if ("1".equals(data.get("returned"))) {
                cohort.returns.add(order);
                String reason=data.getOrDefault("return_reason","");
                cohort.reasons.computeIfAbsent(reason.isBlank()?"原因未登记":reason,k->new HashSet<>()).add(order);
            }
        }
        var result=new ArrayList<Map<String,Object>>();
        groups.forEach((group,c)->{
            var row=new LinkedHashMap<String,Object>();
            row.put("sku",group.sku); row.put("currency",group.currency); row.put("prior",group.prior);
            row.put("orders",c.orders.size()); row.put("returned",c.returns.size()); row.put("missing",c.unknown.size());
            var reasons=new TreeMap<String,Integer>();
            c.reasons.forEach((k,v)->reasons.put(k,v.size()));
            row.put("reasons",reasons); row.put("evidence",c.evidence);
            if (c.unknown.isEmpty()) row.put("rate",BigDecimal.valueOf(100L*c.returns.size())
                    .divide(BigDecimal.valueOf(c.orders.size()),2,RoundingMode.HALF_UP));
            result.add(row);
        });
        return result;
    }

    record Dictionary(int revision,Map<String,String> terms) {}
    Dictionary dictionary(String shop) {
        var rows=s.db.queryForList("""
            select revision,terms from feedback_alias where tenant=? and shop_id=? order by revision desc limit 1
            """,s.tenant(),shop);
        if (rows.isEmpty()) return new Dictionary(0,Map.of());
        return new Dictionary((int)rows.getFirst().get("revision"),s.decode(rows.getFirst().get("terms"),DATA));
    }
    private static String normalize(String term) {
        return term.strip().replaceAll("\\s+"," ");
    }
    static Map<String,String> validated(Map<String,String> entries) {
        if (entries==null || entries.size()>100) throw bad("每店最多 100 条归并规则");
        var terms=new TreeMap<String,String>();
        entries.forEach((source,name)->{
            String key=normalize(source),label=normalize(Objects.toString(name,""));
            if (key.isEmpty() || label.isEmpty() || key.length()>60 || label.length()>60 ||
                    key.contains("=") || label.contains("=") || terms.put(key,label)!=null)
                throw bad("每条规则须包含原词和统一名称，各最多 60 字，原词不可重复");
        });
        if (terms.values().stream().anyMatch(terms::containsKey)) throw bad("请直接指向最终名称，不能循环或多次归并");
        return terms;
    }
    Object update(String shop,String actor,Dictionary input,LocalDate end) {
        s.checkShop(actor,shop);
        var prior=dictionary(shop);
        if (prior.revision!=input.revision) throw conflict("反馈归并规则已更新，请刷新");
        var terms=validated(input.terms);
        if (!terms.equals(prior.terms)) s.db.update("""
            insert into feedback_alias(tenant,shop_id,revision,actor,terms) values(?,?,?,?,?)
            """,s.tenant(),shop,prior.revision+1,actor,s.encode(terms));
        return read(shop,actor,"MONTH",end,null,true);
    }

    record Feedback(String sku,String reason,long issues,long sample,int days,BigDecimal rate,
                    List<Map<String,Object>> sources) {}
    List<Feedback> feedback(String shop,LocalDate day,Instant known) {
        return feedback(shop,day,known,Map.of());
    }
    List<Feedback> feedback(String shop,LocalDate day,Instant known,Map<String,String> terms) {
        var rows=s.db.queryForList("""
            select * from (select o.*,row_number() over(partition by o.sku,o.business_date order by o.seq desc) rn
            from daily_observation o join material m on m.tenant=o.tenant and m.id=o.material_id
            where o.tenant=? and o.shop_id=? and o.business_date between ? and ? and m.created_at<=?) ranked
            where rn=1 order by business_date desc,sku
            """,s.tenant(),shop,day.minusDays(89),day,Timestamp.from(known));
        record Topic(String sku,String reason) {}
        class Counts {
            long sample,issues;
            final List<Map<String,Object>> sources=new ArrayList<>();
        }
        var groups=new LinkedHashMap<Topic,Counts>();
        for (var row:rows) {
            var values=s.decode(row.get("data"),DATA);
            if (values.getOrDefault("feedback_sample","").isBlank()) continue;
            String raw=normalize(values.get("issue_reason"));
            String reason=terms.getOrDefault(raw,raw);
            var topic=new Topic((String)row.get("sku"),reason);
            var counts=groups.computeIfAbsent(topic,k->new Counts());
            long issues=Long.parseLong(values.get("issue_count")),sample=Long.parseLong(values.get("feedback_sample"));
            counts.issues+=issues;
            counts.sample+=sample;
            counts.sources.add(Map.of("reason",raw,"day",row.get("business_date"),"material",row.get("material_id"),
                    "line",row.get("line"),"issues",issues,"sample",sample));
        }
        var result=new ArrayList<Feedback>();
        groups.forEach((k,c)->result.add(new Feedback(k.sku,k.reason,c.issues,c.sample,c.sources.size(),
                BigDecimal.valueOf(c.issues).movePointRight(2).divide(BigDecimal.valueOf(c.sample),2,RoundingMode.HALF_UP),c.sources)));
        result.sort(Comparator.comparingLong(Feedback::issues).reversed().thenComparing(Feedback::sku).thenComparing(Feedback::reason));
        return result;
    }

    // A warehouse observation is a balance. Never sum across snapshots or substitute today's balance.
    private Object closingStock(String shop,ZoneId zone,LocalDate day,Instant asOf) {
        var end=Timestamp.from(day.plusDays(1).atStartOfDay(zone).toInstant());
        var start=Timestamp.from(day.atStartOfDay(zone).toInstant());
        var batches=s.db.queryForList("""
            select * from (select c.id connection_id,c.source_mode,c.remote_id,r.id,r.finished_at,
              row_number() over(partition by c.id order by r.seq desc) rn
              from platform_connection c join platform_sync r on r.tenant=c.tenant and r.connection_id=c.id
              where c.tenant=? and c.shop_id=? and c.enabled and r.state='SUCCEEDED' and r.finished_at>=?
              and r.finished_at<? and r.finished_at<=?
              and not exists(select 1 from platform_stock w where w.tenant=r.tenant and w.run_id=r.id
                             and (w.observed_at<? or w.observed_at>=?))
            ) ranked where rn=1 order by connection_id
            """,s.tenant(),shop,start,end,Timestamp.from(asOf),start,end);
        for (var batch:batches) {
            var rows=s.db.queryForList("""
                select seller_sku,sku_id,warehouse_id,available_qty,committed_qty,observed_at,request_id
                from platform_stock where tenant=? and run_id=?
                order by warehouse_id,sku_id
                """,s.tenant(),batch.get("id"));
            batch.put("balances",rows);
        }
        var manual=new ArrayList<Map<String,Object>>();
        var observations=s.db.queryForList("""
            select * from (select o.*,row_number() over(partition by sku order by seq desc) rn
            from daily_observation o join material m on m.tenant=o.tenant and m.id=o.material_id
            where o.tenant=? and o.shop_id=? and o.business_date=? and m.created_at<=?) ranked where rn=1 order by sku
            """,s.tenant(),shop,day,Timestamp.from(asOf));
        for (var row:observations) {
            var data=s.decode(row.get("data"),DATA);
            if (data.getOrDefault("available_units","").isBlank() || !data.getOrDefault("stock_mode","").isBlank()) continue;
            var estimate=StockPlanning.estimate(data);
            var item=new LinkedHashMap<String,Object>();
            item.put("sku",row.get("sku"));item.put("available",data.get("available_units"));item.put("cover",estimate.cover());
            item.put("gap",estimate.gap());item.put("material_id",row.get("material_id"));item.put("line",row.get("line"));
            manual.add(item);
        }
        return Map.of("batches",batches,"manual",manual);
    }
}

@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/period-reviews")
class PeriodReviewApi {
    private final Store s;
    private final PeriodReviews reviews;
    PeriodReviewApi(Store s,PeriodReviews reviews) {this.s=s;this.reviews=reviews;}
    @GetMapping
    @PreAuthorize("@ss.hasPermission('ecom:diagnosis:query')")
    Object read(@PathVariable String tenant,@PathVariable String shop,@RequestParam String cadence,
                @RequestParam(required=false) LocalDate end,@RequestParam(required=false) Integer revision,Principal actor) {
        return s.feature(tenant,actor.getName(),shop,false,"diagnosis",()->reviews.read(shop,actor.getName(),cadence,end,revision,false));
    }
    @GetMapping("/ratings")
    @PreAuthorize("@ss.hasPermission('ecom:diagnosis:query') and @ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:reviews')")
    Object ratings(@PathVariable String tenant,@PathVariable String shop,@RequestParam LocalDate end,
                   @RequestParam int revision,@RequestParam String connection,
                   @RequestParam(defaultValue="") String product,@RequestParam(defaultValue="") String topic,
                   @RequestParam(defaultValue="1") int page,Principal actor) {
        return s.feature(tenant,actor.getName(),shop,false,"diagnosis",()->{
            s.checkShop(actor.getName(),shop);
            return ReviewTrends.read(s,shop,end,revision,connection,product,topic,page);
        });
    }
    @PutMapping("/topics")
    @PreAuthorize("@ss.hasPermission('ecom:diagnosis:period') and @ss.hasPermission('ecom:diagnosis:query')")
    Object update(@PathVariable String tenant,@PathVariable String shop,@RequestParam LocalDate end,Principal actor,
                  @RequestBody PeriodReviews.Dictionary input) {
        return s.feature(tenant,actor.getName(),shop,true,"diagnosis",()->reviews.update(shop,actor.getName(),input,end));
    }
    @PostMapping
    @PreAuthorize("@ss.hasPermission('ecom:diagnosis:period')")
    Object generate(@PathVariable String tenant,@PathVariable String shop,@RequestParam String cadence,
                    @RequestParam(required=false) LocalDate end,Principal actor) {
        return s.feature(tenant,actor.getName(),shop,true,"diagnosis",()->reviews.read(shop,actor.getName(),cadence,end,null,true));
    }
}
