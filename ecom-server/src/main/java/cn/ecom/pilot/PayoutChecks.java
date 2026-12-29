package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.math.BigDecimal;
import java.security.Principal;
import java.util.*;
import static cn.ecom.pilot.Store.*;

@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/tiktok/{connection}/payouts")
@PreAuthorize("@ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:payout') and @ss.hasPermission('ecom:material:query')")
class PayoutChecks {
    private final Store s;
    private final Materials materials;
    private final PlatformSync sync;
    PayoutChecks(Store s,Materials materials,PlatformSync sync) {this.s=s;this.materials=materials;this.sync=sync;}
    record Pair(@NotBlank String statementBook,@NotBlank String bankBook) {}
    record Ref(int line,String document,String id,String date,BigDecimal amount) {}
    static class Side {
        public BigDecimal amount;
        public String currency;
        public final List<Ref> refs=new ArrayList<>();
        void add(Map<String,String> row,int line,boolean platform) {
            String unit=row.get("currency");
            if (currency!=null && !currency.equals(unit)) throw bad("同一份文件中的同一打款编号不能混用币种");
            currency=unit;
            var value=new BigDecimal(row.get("amount"));
            amount=amount==null?value:amount.add(value);
            refs.add(new Ref(line,row.get("statement_id"),row.get(platform?"transaction_id":"receipt_id"),row.get("posted_on"),value));
        }
    }
    static class Line {
        public final Side statement=new Side(),bank=new Side();
        public BigDecimal difference;
        public String outcome;
        void compare() {
            if (statement.amount==null) outcome="仅银行";
            else if (bank.amount==null) outcome="待到账";
            else if (!bank.currency.equals(statement.currency)) outcome="币种不同";
            else {
                difference=bank.amount.subtract(statement.amount);
                outcome=difference.signum()==0?"一致":"金额不符";
            }
        }
    }
    record Report(String start,String end,Map<String,Line> lines,long exceptions) {}
    static Report match(String remote,List<Map<String,String>> statements,List<Map<String,String>> receipts) {
        if (statements.isEmpty() || receipts.isEmpty()) throw bad("核对需要平台打款和银行到账两份有效明细");
        var base=statements.getFirst();
        var lines=new TreeMap<String,Line>();
        for (boolean platform:List.of(true,false)) {
            int n=1;
            for (var row:platform?statements:receipts) {
                if (!remote.equals(row.get("platform_shop_id")) || !base.get("cycle_start").equals(row.get("cycle_start"))
                        || !base.get("cycle_end").equals(row.get("cycle_end"))) throw bad("请选择对应平台店铺、同一账期的两份原件");
                var line=lines.computeIfAbsent(row.get("payout_id"),k->new Line());
                (platform?line.statement:line.bank).add(row,++n,platform);
            }
        }
        lines.values().forEach(Line::compare);
        return new Report(base.get("cycle_start"),base.get("cycle_end"),lines,
                lines.values().stream().filter(l->!"一致".equals(l.outcome)).count());
    }
    record FromCycle(@NotBlank String cycle,@NotBlank String bankBook) {}
    static String payoutCsv(String shop,String market,String id,FinanceCycles.Cycle data) {
        if (data.payments()==null) throw bad("请先读取打款记录");
        var lines=new StringBuilder("platform_shop_id,market,cycle_start,cycle_end,posted_on,payout_id,statement_id,transaction_id,currency,amount\n");
        int count=0;
        for (var p:data.payments()) {
            if (!"PAID".equals(p.status())) continue;
            lines.append(String.join(",",FinanceCycles.identifier(shop),FinanceCycles.identifier(market),data.start().toString(),
                    data.end().toString(),p.day().toString(),FinanceCycles.identifier(p.id()),"cycle-"+id,p.id(),
                    p.currency(),p.paid().toPlainString())).append('\n');
            count++;
        }
        if (count==0) throw bad("该周期没有已打款明细");
        return lines.toString();
    }

    @PostMapping("/from-cycle")
    Object fromCycle(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                     Principal principal,@Valid @RequestBody FromCycle input) {
        String actor=principal.getName();
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            s.checkShop(actor,shop);
            if (!s.rbac.has(tenant,actor,"ecom:material:create")) throw s.denied(tenant,actor,shop,"缺少生成打款资料权限");
            s.checkMaterial(actor,input.bankBook);
            var c=sync.connection(shop,connection);
            var snapshot=s.one("select id,payload from finance_cycle where tenant=? and connection_id=? and id=?",tenant,connection,input.cycle);
            var data=s.decode(snapshot.get("payload"),new TypeReference<FinanceCycles.Cycle>(){});
            String id=(String)snapshot.get("id");
            var csv=payoutCsv((String)c.get("remote_id"),(String)c.get("market"),id,data);
            var material=materials.ingest(tenant,shop,"PAYOUT_BOOK","TikTok-Paid-"+id+".csv",
                    csv.getBytes(java.nio.charset.StandardCharsets.UTF_8),actor);
            return create(tenant,shop,connection,principal,new Pair((String)material.get("id"),input.bankBook));
        });
    }

    @PostMapping Object create(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                               Principal principal,@Valid @RequestBody Pair pair) {
        String actor=principal.getName();
        return s.feature(tenant,actor,shop,true,"diagnosis",()->{
            s.checkShop(actor,shop);
            var c=sync.connection(shop,connection);
            if (!Boolean.TRUE.equals(c.get("shop_enabled"))) throw conflict("店铺已停用");
            s.checkMaterial(actor,pair.statementBook); s.checkMaterial(actor,pair.bankBook);
            var existing=s.db.queryForList("""
                select id from payout_check where tenant=? and connection_id=? and statement_book=? and bank_book=?
                """,String.class,tenant,connection,pair.statementBook,pair.bankBook);
            if (!existing.isEmpty()) return Map.of("id",existing.getFirst());
            var report=match((String)c.get("remote_id"),materials.rows(pair.statementBook,"PAYOUT_BOOK",shop),
                    materials.rows(pair.bankBook,"BANK_BOOK",shop));
            var check=id();
            s.db.update("""
                insert into payout_check(tenant,id,connection_id,statement_book,bank_book,actor,result,cycle_start,cycle_end,exception_count)
                values(?,?,?,?,?,?,?,?,?,?)
                """,tenant,check,connection,pair.statementBook,pair.bankBook,actor,s.encode(report),report.start,report.end,report.exceptions);
            return Map.of("id",check);
        });
    }
    @GetMapping Object history(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                               Principal principal,@RequestParam(required=false)String id) {
        String actor=principal.getName();
        return s.feature(tenant,actor,shop,false,"diagnosis",()->{
            s.checkShop(actor,shop); sync.connection(shop,connection);
            var list=s.db.queryForList("""
                select p.id,p.statement_book,p.bank_book,p.actor,p.created_at from payout_check p
                join material a on p.tenant=a.tenant and p.statement_book=a.id
                join material b on p.tenant=b.tenant and p.bank_book=b.id
                where p.tenant=? and p.connection_id=? and
                """+s.scope(actor,"material","a.created_by")+" and "+s.scope(actor,"material","b.created_by")
                +" order by p.created_at desc",tenant,connection);
            if (list.isEmpty()) return Map.of("history",list);
            String target=id==null?(String)list.getFirst().get("id"):id;
            if (list.stream().noneMatch(r->r.get("id").equals(target))) throw bad("对账记录不可见");
            var row=s.one("select result from payout_check where tenant=? and id=? and connection_id=?",tenant,target,connection);
            var reviews=s.db.queryForList("""
                select payout_id,revision,state,note,actor,created_at from payout_review
                where tenant=? and check_id=? order by payout_id,revision desc""",tenant,target);
            return Map.of("history",list,"id",target,"reviews",reviews,
                    "report",s.decode(row.get("result"),new TypeReference<Map<String,Object>>(){}));
        });
    }

    record Decision(@NotBlank @Size(max=160) String payout,@NotNull @Min(0) Integer revision,
                    @NotNull Boolean reviewed,@NotBlank @Size(max=500) String note) {}

    @PutMapping("/{id}/review")
    void review(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                @PathVariable String id,Principal principal,@Valid @RequestBody Decision decision) {
        String actor=principal.getName();
        s.feature(tenant,actor,shop,true,"diagnosis",()->{
            if (!s.rbac.has(tenant,actor,"ecom:sync:review")) throw s.denied(tenant,actor,id,"缺少对账复查权限");
            s.checkShop(actor,shop);
            if (!Boolean.TRUE.equals(sync.connection(shop,connection).get("shop_enabled"))) throw conflict("店铺已停用");
            var check=s.one("select statement_book,bank_book,result from payout_check where tenant=? and connection_id=? and id=?",tenant,connection,id);
            s.checkMaterial(actor,(String)check.get("statement_book"));
            s.checkMaterial(actor,(String)check.get("bank_book"));
            var report=s.decode(check.get("result"),new TypeReference<com.fasterxml.jackson.databind.JsonNode>(){});
            var line=report.path("lines").path(decision.payout);
            if (line.isMissingNode() || "一致".equals(line.path("outcome").asText())) throw bad("只能复查该报告内的差异项");
            var last=s.db.queryForList("""
                    select state,revision from payout_review where tenant=? and check_id=? and payout_id=?
                    order by revision desc limit 1""",tenant,id,decision.payout);
            int current=last.isEmpty()?0:(int)last.getFirst().get("revision");
            boolean done=!last.isEmpty() && "REVIEWED".equals(last.getFirst().get("state"));
            if (decision.revision!=current || decision.reviewed==done) throw conflict("复核状态已变化，请刷新后再操作");
            s.db.update("""
                insert into payout_review(tenant,check_id,payout_id,revision,actor,state,note)
                values(?,?,?,?,?,?,?)""",tenant,id,decision.payout,current+1,actor,done?"OPEN":"REVIEWED",decision.note.strip());
            return null;
        });
    }

    static List<Map<String,Object>> pending(Store s,String tenant,String actor) {
        // Rank only visible pairs. A replacement book starts a new review, never inherits a previous disposition.
        return s.db.queryForList("""
            with ranked as (
              select p.tenant,p.id,c.shop_id,c.source_mode,c.id connection_id,p.cycle_end,p.cycle_start,p.exception_count,
                     row_number() over(partition by p.connection_id,p.cycle_start,p.cycle_end order by p.created_at desc,p.id desc) as pos
              from payout_check p join platform_connection c on p.tenant=c.tenant and p.connection_id=c.id
              join material a on p.tenant=a.tenant and p.statement_book=a.id
              join material b on p.tenant=b.tenant and p.bank_book=b.id
              where p.tenant=? and c.enabled and c.shop_id in (
            """+Store.VISIBLE_SHOPS+") and "+s.scope(actor,"material","a.created_by")+" and "+s.scope(actor,"material","b.created_by")+"""
            ), counts as (
              select r.shop_id,r.source_mode,r.connection_id,r.id,r.cycle_start,r.cycle_end,
                     r.exception_count-(select count(*) from payout_review v
                     where v.tenant=r.tenant and v.check_id=r.id and v.state='REVIEWED' and not exists (
                       select 1 from payout_review n where n.tenant=v.tenant and n.check_id=v.check_id
                         and n.payout_id=v.payout_id and n.revision>v.revision)) as pending
              from ranked r where r.pos=1 and r.exception_count>0
            )
            select * from counts where pending>0 order by cycle_end desc limit 100
            """,tenant,tenant,actor);
    }
}
