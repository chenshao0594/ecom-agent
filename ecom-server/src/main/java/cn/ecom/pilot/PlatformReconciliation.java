package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static cn.ecom.pilot.Store.*;

@Service
class PlatformReconciliation {
    // Rank across all successful runs before filtering by order date. Staging is never a source of business facts.
    static final String LATEST_ORDERS="""
        with versions as (select o.*,row_number() over(partition by o.order_id order by o.updated_sec desc,r.seq desc) as rn
        from platform_order o join platform_sync r on r.tenant=o.tenant and r.id=o.run_id
        where r.tenant=? and r.connection_id=? and r.state='SUCCEEDED' and r.seq<=?)
        """;
    private static final TypeReference<Map<String,Object>> OBJECT=new TypeReference<>(){};
    private final Store s;
    private final Materials materials;
    PlatformReconciliation(Store s,Materials materials) { this.s=s; this.materials=materials; }

    Map<String,Object> run(String connection,String id) {
        return s.one("select "+PlatformSync.RUN_FIELDS+" from platform_sync where tenant=? and connection_id=? and id=?",s.tenant(),connection,id);
    }
    Map<String,Object> published(String connection,String id) {
        var row=run(connection,id);
        if (!"SUCCEEDED".equals(row.get("state"))) throw conflict("请选择已经完成的同步批次");
        return row;
    }
    Map<String,Object> facts(String conn,String run,String kind,int after,int size) {
        var r=published(conn,run);
        List<Map<String,Object>> rows;
        int total;
        if ("orders".equals(kind)) {
            Object[] args={s.tenant(),conn,r.get("seq")};
            total=s.db.queryForObject(LATEST_ORDERS+"select count(*) from versions where rn=1",Integer.class,args);
            rows=s.db.queryForList(LATEST_ORDERS+"""
                select order_id,state,currency,total_amount,business_date,updated_sec,items,request_id from versions
                where rn=1 order by business_date desc,order_id limit ? offset ?""",s.tenant(),conn,r.get("seq"),size,after);
            for (var row:rows) row.put("items",s.decode(row.get("items"),new TypeReference<List<Map<String,String>>>(){}));
        } else if ("stock".equals(kind)) {
            total=s.db.queryForObject("select count(*) from platform_stock where tenant=? and run_id=?",Integer.class,s.tenant(),run);
            rows=s.db.queryForList("""
                select sku_id,warehouse_id,product_id,seller_sku,available_qty,committed_qty,observed_at,request_id from platform_stock
                where tenant=? and run_id=? order by sku_id,warehouse_id limit ? offset ?""",s.tenant(),run,size,after);
        } else throw bad("无效的同步明细类型");
        return Map.of("total",total,"rows",rows);
    }

    void requireCoverage(String conn,Map<String,Object> run,LocalDate day,ZoneId zone) {
        if (day==null) throw bad("请选择订单经营日");
        long min=s.db.queryForObject("select min(since_sec) from platform_sync where tenant=? and connection_id=? and state='SUCCEEDED' and seq<=?",
                Long.class,s.tenant(),conn,run.get("seq"));
        if (min>day.atStartOfDay(zone).toEpochSecond() || ((Number)run.get("until_sec")).longValue()<day.plusDays(1).atStartOfDay(zone).toEpochSecond())
            throw bad("同步范围未覆盖所选完整经营日，请补拉历史或选择较新的批次");
    }
    record BookRow(int line,Map<String,String> data) {}
    record Key(String id,String warehouse) implements Comparable<Key> {
        @Override public int compareTo(Key other) { int first=id.compareTo(other.id); return first==0?warehouse.compareTo(other.warehouse):first; }
        String label() { return warehouse.isEmpty()?id:id+" / "+warehouse; }
    }
    String reconcile(Map<String,Object> c,String runId,LocalDate day,String orderBook,String stockBook,String actor) {
        s.checkMaterial(actor,orderBook);
        s.checkMaterial(actor,stockBook);
        if (orderBook==null && stockBook==null) throw bad("至少选择一份独立核对表");
        String conn=(String)c.get("id");
        var run=published(conn,runId);
        ZoneId zone=ZoneId.of((String)c.get("time_zone"));
        if (orderBook!=null) {
            requireCoverage(conn,run,day,zone);
        } else day=((Timestamp)run.get("finished_at")).toInstant().atZone(zone).toLocalDate();
        String signature=TikTokShop.digest(day+"|"+orderBook+"|"+stockBook);
        var prior=s.db.queryForList("select id from platform_recon where tenant=? and run_id=? and fingerprint=?",String.class,s.tenant(),runId,signature);
        if (!prior.isEmpty()) return prior.getFirst();
        var orders=book(c,orderBook,"ORDER_BOOK",day); var stock=book(c,stockBook,"STOCK_BOOK",day);
        String id=id(); String tenant=s.tenant();
        s.db.update("insert into platform_recon(tenant,id,run_id,business_date,order_book,stock_book,fingerprint,actor,summary) values(?,?,?,?,?,?,?,?,?)",
                tenant,id,runId,day,orderBook,stockBook,signature,actor,"{}");
        var summary=new TreeMap<String,Integer>(); var batch=new ArrayList<Object[]>(); int index=0;
        if (orderBook!=null) {
            var rows=s.db.queryForList(LATEST_ORDERS+"""
                select order_id,state,currency,total_amount,updated_sec,request_id from versions where rn=1 and business_date=? order by order_id
                """,tenant,conn,run.get("seq"),day);
            index=compare(id,"ORDER",orders,rows,summary,batch,index);
        }
        if (stockBook!=null) {
            var rows=s.db.queryForList("""
                select sku_id,warehouse_id,seller_sku,available_qty,committed_qty,observed_at,request_id
                from platform_stock where tenant=? and run_id=? order by sku_id,warehouse_id""",tenant,runId);
            compare(id,"STOCK",stock,rows,summary,batch,index);
        }
        flush(batch);
        s.db.update("update platform_recon set summary=? where tenant=? and id=?",s.encode(summary),tenant,id);
        return id;
    }
    private static final Set<String> ORDER_FIELDS=Set.of("platform_shop_id","market","business_date","order_id","currency","total_amount","status");
    private static final Set<String> STOCK_FIELDS=Set.of("platform_shop_id","market","observed_at","sku_id","warehouse_id","available_quantity","committed_quantity");

    private Map<Key,BookRow> book(Map<String,Object> c,String id,String kind,LocalDate day) {
        var result=new TreeMap<Key,BookRow>();
        if (id==null) return result;
        var rows=materials.rows(id,kind,(String)c.get("shop_id"));
        String observed=null;
        for (int i=0;i<rows.size();i++) {
            var row=rows.get(i);
            if (!c.get("remote_id").equals(row.get("platform_shop_id"))) throw bad("核对表的平台店铺编号与连接不符");
            boolean order=kind.equals("ORDER_BOOK");
            if (order && !day.toString().equals(row.get("business_date"))) throw bad("订单核对表须为所选经营日的完整台账");
            if (!order) {
                String instant=Instant.parse(row.get("observed_at")).toString();
                if (observed!=null && !observed.equals(instant)) throw bad("仓库核对表须采用同一快照时点");
                observed=instant;
            }
            var visible=new LinkedHashMap<>(row);
            visible.keySet().retainAll(order?ORDER_FIELDS:STOCK_FIELDS);
            result.put(new Key(row.get(order?"order_id":"sku_id"),order?"":row.get("warehouse_id")),new BookRow(i+2,visible));
        }
        return result;
    }
    private int compare(String id,String kind,Map<Key,BookRow> books,List<Map<String,Object>> remote,Map<String,Integer> summary,List<Object[]> batch,int n) {
        boolean order=kind.equals("ORDER");
        for (var r:remote) {
            var key=new Key((String)r.get(order?"order_id":"sku_id"),order?"":(String)r.get("warehouse_id"));
            append(id,kind,key,r,books.remove(key),summary,batch,++n);
        }
        for (var entry:books.entrySet()) append(id,kind,entry.getKey(),null,entry.getValue(),summary,batch,++n);
        return n;
    }
    private void append(String id,String kind,Key key,Map<String,Object> remote,BookRow row,Map<String,Integer> summary,List<Object[]> batch,int n) {
        var detail=new LinkedHashMap<String,Object>(); var changes=new ArrayList<String>(); var delta=new TreeMap<String,BigDecimal>();
        detail.put("platform",remote); detail.put("book",row);
        String result;
        if (remote==null) result="BOOK_ONLY";
        else if (row==null) result="PLATFORM_ONLY";
        else {
            var local=row.data; boolean unknown=false;
            if (kind.equals("ORDER")) {
                if (remote.get("currency")==null || remote.get("total_amount")==null) { unknown=true; changes.add("平台金额或币种待补"); }
                if (remote.get("currency")!=null && !local.get("currency").equals(remote.get("currency"))) changes.add("币种不同");
                else if (!unknown) measure("买家支付总额",remote.get("total_amount"),local.get("total_amount"),delta,changes);
                if (!local.getOrDefault("status","").isEmpty() && !local.get("status").equals(remote.get("state"))) changes.add("订单状态不同");
            } else {
                measure("可售量",remote.get("available_qty"),local.get("available_quantity"),delta,changes);
                if (!local.getOrDefault("committed_quantity","").isEmpty()) {
                    if (remote.get("committed_qty")==null) { unknown=true; changes.add("平台预留量待补"); }
                    else measure("预留量",remote.get("committed_qty"),local.get("committed_quantity"),delta,changes);
                }
            }
            result=unknown?"INCOMPLETE":changes.isEmpty()?"MATCH":"DIFFERENT";
        }
        detail.put("changes",changes); detail.put("delta",delta);
        summary.merge(result,1,Integer::sum);
        batch.add(new Object[]{s.tenant(),id,n,kind,key.label(),result,s.encode(detail)});
        if (batch.size()==250) flush(batch);
    }
    private void measure(String name,Object a,String b,Map<String,BigDecimal> deltas,List<String> changes) {
        var delta=new BigDecimal(a.toString()).subtract(new BigDecimal(b));
        if (delta.signum()!=0) { deltas.put(name,delta); changes.add(name+"不同"); }
    }
    private void flush(List<Object[]> batch) {
        if (batch.isEmpty()) return;
        s.db.batchUpdate("insert into platform_difference(tenant,report_id,line_no,kind,identity_label,result,detail) values(?,?,?,?,?,?,?)",batch);
        batch.clear();
    }
    Map<String,Object> report(String connection,String id) {
        var row=s.one("""
            select p.id,p.run_id,p.business_date,p.order_book,p.stock_book,p.actor,p.created_at,p.summary
            from platform_recon p join platform_sync r on r.tenant=p.tenant and r.id=p.run_id
            where p.tenant=? and p.id=? and r.connection_id=?""",s.tenant(),id,connection);
        row.put("summary",s.decode(row.get("summary"),OBJECT)); return row;
    }
    Map<String,Object> details(String conn,String id,String filter,int offset,int size) {
        var report=report(conn,id);
        if (!Set.of("ALL","OPEN","MATCH","DIFFERENT","INCOMPLETE","BOOK_ONLY","PLATFORM_ONLY").contains(filter)) throw bad("无效的对账筛选条件");
        String where=" where d.tenant=? and d.report_id=?";
        if (filter.equals("OPEN")) where+=" and d.result<>'MATCH' and coalesce(v.state,'OPEN')<>'REVIEWED'";
        else if (!filter.equals("ALL")) where+=" and d.result='"+filter+"'";
        String from="""
             from platform_difference d left join platform_review v on v.tenant=d.tenant and v.report_id=d.report_id and v.line_no=d.line_no and
             v.revision=(select max(v2.revision) from platform_review v2 where v2.tenant=d.tenant and v2.report_id=d.report_id and v2.line_no=d.line_no)
            """;
        int total=s.db.queryForObject("select count(*)"+from+where,Integer.class,s.tenant(),id);
        var rows=s.db.queryForList("select d.line_no,d.kind,d.identity_label,d.result,d.detail,v.revision,v.state,v.note,v.actor,v.created_at"+from+where+
                " order by d.line_no limit ? offset ?",s.tenant(),id,size,offset);
        for (var row:rows) {
            var detail=s.decode(row.get("detail"),OBJECT);
            // Old reports may contain extra columns from the private uploaded file.
            if (detail.get("book") instanceof Map<?,?> book && book.get("data") instanceof Map<?,?> data)
                data.keySet().retainAll("ORDER".equals(row.get("kind"))?ORDER_FIELDS:STOCK_FIELDS);
            row.put("detail",detail);
        }
        return Map.of("report",report,"total",total,"rows",rows);
    }
    List<Map<String,Object>> history(String conn,String id,int line) {
        report(conn,id);
        s.one("select line_no from platform_difference where tenant=? and report_id=? and line_no=?",s.tenant(),id,line);
        return s.db.queryForList("select revision,state,note,actor,created_at from platform_review where tenant=? and report_id=? and line_no=? order by revision desc",s.tenant(),id,line);
    }
    void review(String conn,String id,int line,int expected,String state,String note,String actor) {
        var old=history(conn,id,line);
        int latest=old.isEmpty()?0:((Number)old.getFirst().get("revision")).intValue();
        if (expected!=latest) throw conflict("差异已被处理，请刷新");
        if ("MATCH".equals(s.one("select result from platform_difference where tenant=? and report_id=? and line_no=?",s.tenant(),id,line).get("result"))) throw bad("一致项无需复查");
        s.db.update("insert into platform_review(tenant,report_id,line_no,revision,actor,state,note) values(?,?,?,?,?,?,?)",
                s.tenant(),id,line,latest+1,actor,state,note);
    }
}
