package cn.ecom.pilot;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Elapsed time includes authorization and paging. Persist only with the result transaction. */
final class AnalyticsRead {
    private final Instant started=Instant.now();
    private final long tick=System.nanoTime();

    Map<String,Object> report(Store s,String actor,Map<String,Object> receipt) {
        save(s,actor,(String)receipt.get("id"),(boolean)receipt.get("reused"),null,null,null);
        return receipt;
    }
    void save(Store s,String actor,String report,boolean reused,String item,Integer revision,String metric) {
        s.db.update("""
            insert into shop_analytics_read(tenant,id,report_id,actor,started_at,elapsed_ms,reused,entity_id,insight_revision,metric)
            values(?,?,?,?,?,?,?,?,?,?)""",s.tenant(),Store.id(),report,actor,Timestamp.from(started),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-tick),reused,item,revision,metric);
    }
}
