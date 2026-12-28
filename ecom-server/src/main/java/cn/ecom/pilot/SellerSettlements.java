package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static cn.ecom.pilot.Store.*;

@Service
class SellerSettlements {
    private final Store s;
    private final PlatformSync sync;
    private final PlatformReconciliation recon;
    private final Materials materials;
    private final TikTokShop client;
    private static final TypeReference<Map<String,String>> COSTS=new TypeReference<>(){};
    private static final String FIELDS="id,seq,actor,business_date,book_id,state,total,processed,failures,next_at,message,created_at,finished_at";
    SellerSettlements(Store s,PlatformSync sync,PlatformReconciliation recon,Materials materials,TikTokShop client) {
        this.s=s; this.sync=sync; this.recon=recon; this.materials=materials; this.client=client;
    }

    // Freeze the order population at a successful run. Later refunds are separate observations.
    String start(Map<String,Object> c,String runId,String actor,String key,LocalDate day,String book) {
        String tenant=s.tenant(),conn=(String)c.get("id"),shop=(String)c.get("shop_id");
        s.checkMaterial(actor,book);
        var run=recon.published(conn,runId);
        var prior=s.db.queryForList("select id,business_date,book_id from platform_settlement where tenant=? and run_id=? and request_key=?",
                tenant,runId,key);
        if (!prior.isEmpty()) {
            var r=prior.getFirst();
            if (!Objects.equals(book,r.get("book_id")) || !day.toString().equals(r.get("business_date").toString()))
                throw conflict("同一请求号已用于其他结算核对");
            return (String)r.get("id");
        }
        if (!sync.allowed(c,actor)) throw conflict("连接、店铺或负责人授权已失效");
        if (!s.db.queryForList("""
            select 1 from platform_settlement b join platform_sync r on r.tenant=b.tenant and r.id=b.run_id
            where r.tenant=? and r.connection_id=? and b.state in ('QUEUED','RUNNING')""",tenant,conn).isEmpty())
            throw conflict("本店已有结算读取任务，请在完成后重试");
        recon.requireCoverage(conn,run,day,ZoneId.of((String)c.get("time_zone")));
        var ledger=new LinkedHashMap<String,PlatformReconciliation.BookRow>();
        int line=1;
        for (var row:materials.rows(book,"SETTLEMENT_BOOK",shop)) {
            if (!c.get("remote_id").equals(row.get("platform_shop_id")) || !day.toString().equals(row.get("business_date")))
                throw bad("结算台账必须与平台店铺和下单经营日一致");
            ledger.put(row.get("order_id"),new PlatformReconciliation.BookRow(++line,row));
        }
        var orders=s.db.queryForList(PlatformReconciliation.LATEST_ORDERS+"""
            select order_id,state,currency,total_amount from versions where rn=1 and business_date=? order by order_id
            """,tenant,conn,run.get("seq"),day);
        String batch=id();
        s.db.update("""
            insert into platform_settlement(tenant,id,run_id,request_key,actor,business_date,book_id,state,total)
            values(?,?,?,?,?,?,?,'QUEUED',?)""",tenant,batch,runId,key,actor,day,book,orders.size());
        var rows=new ArrayList<Object[]>();
        for (var order:orders) {
            String number=(String)order.get("order_id");
            rows.add(line(batch,number,order,ledger.remove(number)));
        }
        ledger.forEach((number,local)->rows.add(line(batch,number,Map.of(),local)));
        if (!rows.isEmpty()) s.db.batchUpdate("""
            insert into settlement_line(tenant,batch_id,order_id,order_state,payment,payment_currency,book_line,book_amount,book_currency,costs,result)
            values(?,?,?,?,?,?,?,?,?,?,?)""",rows,200,(ps,args)->{
                for(int i=0;i<args.length;i++) ps.setObject(i+1,args[i]);
            });
        if (orders.isEmpty()) end(batch,"SUCCEEDED","当天没有平台订单");
        return batch;
    }
    private Object[] line(String batch,String order,Map<String,Object> remote,PlatformReconciliation.BookRow local) {
        Map<String,String> data=local==null?Map.of():local.data();
        var costs=new TreeMap<String,String>();
        for (var k:Materials.EXTERNAL_COSTS) if (!data.getOrDefault(k,"").isBlank()) costs.put(k,data.get(k));
        return new Object[]{s.tenant(),batch,order,remote.get("state"),remote.get("total_amount"),remote.get("currency"),
                local==null?null:local.line(),local==null?null:new BigDecimal(data.get("settlement_amount")),data.get("currency"),
                costs.isEmpty()?null:s.encode(costs),remote.isEmpty()?"BOOK_ONLY":"WAITING"};
    }

    record Job(String tenant,String batch,String shop,String actor,String conn,String remote,String market,String mode,
               String lease,int failures,boolean hasBook,Map<String,Object> line) {}
    @Scheduled(fixedDelayString="${ecom.settlement.tick-ms:700}",initialDelayString="${ecom.initial-delay-ms:1500}")
    void tick() {
        var due=s.db.queryForList("""
            select tenant,id from platform_settlement where state in ('QUEUED','RUNNING') and next_at<=current_timestamp(6)
              and (lease_until is null or lease_until<=current_timestamp(6)) order by next_at,seq limit 6""");
        for (var row:due) try { advance((String)row.get("tenant"),(String)row.get("id")); }
        catch (RuntimeException ex) {
            LoggerFactory.getLogger(getClass()).warn("结算任务 {} 等待恢复 ({})",row.get("id"),ex.getClass().getSimpleName());
        }
    }
    private Job claim(String batch) {
        String tenant=s.tenant();
        s.lockWorkspace(tenant);
        var rows=s.db.queryForList("""
            select b.actor,b.book_id,b.failures,r.connection_id,c.shop_id from platform_settlement b
            join platform_sync r on r.tenant=b.tenant and r.id=b.run_id
            join platform_connection c on c.tenant=r.tenant and c.id=r.connection_id
            where b.tenant=? and b.id=? and b.state in ('QUEUED','RUNNING') and b.next_at<=current_timestamp(6)
            and (b.lease_until is null or b.lease_until<=current_timestamp(6))""",tenant,batch);
        if (rows.isEmpty()) return null;
        var r=rows.getFirst();
        String shop=(String)r.get("shop_id"),actor=(String)r.get("actor"),conn=(String)r.get("connection_id");
        var c=sync.connection(shop,conn);
        if (!sync.allowed(c,actor)) { end(batch,"STOPPED","店铺、成员或套餐授权已失效"); return null; }
        var line=s.one("select order_id,book_currency,book_amount,costs from settlement_line where tenant=? and batch_id=? and result='WAITING' order by order_id limit 1",tenant,batch);
        String lease=id();
        s.db.update("update platform_settlement set state='RUNNING',lease_id=?,lease_until=timestampadd(second,90,current_timestamp(6)) where tenant=? and id=?",
                lease,tenant,batch);
        return new Job(tenant,batch,shop,actor,conn,(String)c.get("remote_id"),(String)c.get("market"),(String)c.get("source_mode"),
                lease,((Number)r.get("failures")).intValue(),r.get("book_id")!=null,line);
    }
    private boolean valid(Job j) {
        s.lockWorkspace(j.tenant);
        if (s.db.queryForList("""
            select 1 from platform_settlement where tenant=? and id=? and state='RUNNING' and lease_id=? and lease_until>current_timestamp(6)
            """,j.tenant,j.batch,j.lease).isEmpty()) return false;
        var c=sync.connection(j.shop,j.conn);
        if (sync.allowed(c,j.actor) && j.remote.equals(c.get("remote_id"))) return true;
        end(j.batch,"STOPPED","店铺或授权已变更");
        return false;
    }
    void advance(String tenant,String batch) {
        var j=s.scoped(tenant,()->claim(batch));
        if (j==null) return;
        TikTokShop.Settlement response;
        try {
            var a=client.account(tenant,j.shop,j.market,j.mode);
            if (!a.remoteId().equals(j.remote)) throw new TikTokShop.Failure("授权店铺已变更",false,0);
            response=client.settlement(a,client.authorize(a,j.market),(String)j.line.get("order_id"));
        } catch (RuntimeException e) {
            var problem=e instanceof TikTokShop.Failure f?f:new TikTokShop.Failure("无法读取平台结算，请检查店铺和授权",false,0);
            s.scoped(tenant,()->{
                if (!valid(j)) return null;
                int attempt=j.failures+1;
                if (problem.retry && attempt<=5) {
                    long wait=Math.min(86400,Math.max(problem.waitSeconds,1L<<attempt));
                    s.db.update("update platform_settlement set failures=?,next_at=?,lease_id=null,lease_until=null,message=? where tenant=? and id=?",
                            attempt,Timestamp.from(Instant.now().plusSeconds(wait)),problem.getMessage(),tenant,batch);
                } else end(batch,"FAILED",problem.getMessage());
                return null;
            });
            return;
        }
        s.scoped(tenant,()->{ if (valid(j)) save(j,response); return null; });
    }
    private void end(String batch,String state,String message) {
        s.db.update("update platform_settlement set state=?,message=?,finished_at=current_timestamp(6),lease_id=null,lease_until=null where tenant=? and id=?",
                state,message,s.tenant(),batch);
    }
    private void save(Job j,TikTokShop.Settlement r) {
        String result;
        BigDecimal difference=null,contribution=null;
        if (r.net()==null) result="UNSETTLED";
        else if (!j.hasBook) result="UNCOMPARED";
        else if (j.line.get("book_amount")==null) result="PLATFORM_ONLY";
        else if (!Objects.equals(j.line.get("book_currency"),r.currency())) result="CURRENCY";
        else {
            difference=r.net().subtract((BigDecimal)j.line.get("book_amount"));
            result=difference.signum()==0?"MATCH":"DIFFERENCE";
            if (j.line.get("costs")!=null) {
                var costs=s.decode(j.line.get("costs"),COSTS);
                contribution=r.net();
                for (var field:Materials.EXTERNAL_COSTS) contribution=contribution.subtract(new BigDecimal(costs.get(field)));
            }
        }
        s.db.update("""
            update settlement_line set request_id=?,checked_at=current_timestamp(6),currency=?,revenue=?,fee_tax=?,shipping=?,net=?,
            statements=?,difference=?,contribution=?,result=? where tenant=? and batch_id=? and order_id=?""",
            r.request(),r.currency(),r.revenue(),r.fees(),r.shipping(),r.net(),s.encode(r.statements()),difference,contribution,result,
            j.tenant,j.batch,j.line.get("order_id"));
        s.db.update("""
            update platform_settlement set processed=processed+1,failures=0,message='',lease_id=null,lease_until=null,next_at=current_timestamp(6)
            where tenant=? and id=?""",j.tenant,j.batch);
        if (!s.db.queryForList("select 1 from platform_settlement where tenant=? and id=? and processed=total",j.tenant,j.batch).isEmpty())
            end(j.batch,"SUCCEEDED","");
    }

    List<Map<String,Object>> history(String run) {
        return s.db.queryForList("select "+FIELDS+" from platform_settlement where tenant=? and run_id=? order by seq desc",s.tenant(),run);
    }
    Map<String,Object> detail(String run,String batch,int offset,int size) {
        String tenant=s.tenant();
        var info=s.one("select "+FIELDS+" from platform_settlement where tenant=? and run_id=? and id=?",tenant,run,batch);
        if (!"SUCCEEDED".equals(info.get("state"))) return Map.of("batch",info);
        var totals=s.db.queryForList("""
            select currency,count(*) as settled,sum(net) as net,count(contribution) as costed,sum(contribution) as contribution
            from settlement_line where tenant=? and batch_id=? and net is not null group by currency order by currency""",tenant,batch);
        var rows=s.db.queryForList("select * from settlement_line where tenant=? and batch_id=? order by order_id limit ? offset ?",tenant,batch,size,offset);
        var reviews=new HashMap<String,List<Map<String,Object>>>();
        if (!rows.isEmpty()) {
            for (var r:s.db.queryForList("""
                select order_id,actor,revision,state,note,created_at from settlement_review where tenant=? and batch_id=?
                and order_id between ? and ? order by revision desc""",tenant,batch,rows.getFirst().get("order_id"),rows.getLast().get("order_id")))
                reviews.computeIfAbsent((String)r.get("order_id"),k->new ArrayList<>()).add(r);
        }
        for (var r:rows) {
            if (r.get("costs")!=null) r.put("costs",s.decode(r.get("costs"),COSTS));
            if (r.get("statements")!=null) r.put("statements",s.decode(r.get("statements"),new TypeReference<List<String>>(){}));
            r.put("reviews",reviews.getOrDefault(r.get("order_id"),List.of()));
        }
        var counts=s.db.queryForList("select result,count(*) as n from settlement_line where tenant=? and batch_id=? group by result order by result",tenant,batch);
        return Map.of("batch",info,"totals",totals,"rows",rows,"counts",counts,
                "total",counts.stream().mapToInt(m->((Number)m.get("n")).intValue()).sum());
    }
    void review(String run,String batch,String order,String actor,int version,String state,String note) {
        s.one("""
            select l.order_id from settlement_line l join platform_settlement b on b.tenant=l.tenant and b.id=l.batch_id
            where b.tenant=? and b.run_id=? and b.id=? and b.state='SUCCEEDED' and l.order_id=?""",s.tenant(),run,batch,order);
        int current=s.db.queryForObject("select coalesce(max(revision),0) from settlement_review where tenant=? and batch_id=? and order_id=?",
                Integer.class,s.tenant(),batch,order);
        if (current!=version) throw conflict("结算复查意见已更新，请刷新后重试");
        s.db.update("insert into settlement_review(tenant,batch_id,order_id,revision,actor,state,note) values(?,?,?,?,?,?,?)",
                s.tenant(),batch,order,current+1,actor,state,note);
    }
}
