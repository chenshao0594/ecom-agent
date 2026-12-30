package cn.ecom.pilot;

import java.util.*;
import static cn.ecom.pilot.Store.*;

/** Serialize admission across application replicas, never across a remote model call. */
final class ModelCapacity {
    // All usage views use model_trial alias t. An active reservation is not a lost receipt.
    static final String MISSING_TRIAL="""
        t.meter_state='UNKNOWN' and not exists (
            select 1 from model_slot slot where slot.tenant=t.tenant and slot.kind='TRIAL'
            and slot.run_id=t.run_id and slot.expires_at>current_timestamp(6))
        """;

    private ModelCapacity() {}
    record Limits(int revision,int globalLimit,int tenantLimit) {}
    static Limits lock(Store s) {
        // Always lock the permanent first row, even while publishing a new limit.
        s.one("select revision from model_capacity where revision=1 for update");
        return s.db.queryForObject("""
                select revision,global_limit,tenant_limit from model_capacity order by revision desc limit 1 for update""",
                (r,i)->new Limits(r.getInt(1),r.getInt(2),r.getInt(3)));
    }

    static boolean acquire(Store s,String tenant,String kind,String run) {
        var limits=lock(s);
        s.db.update("delete from model_slot where expires_at<=current_timestamp(6)");
        // Locking reads see the latest committed slots even after an earlier tenant snapshot.
        var owners=s.db.queryForList("select tenant from model_slot for update",String.class);
        if (owners.size()>=limits.globalLimit || Collections.frequency(owners,tenant)>=limits.tenantLimit)
            return false;
        s.db.update("""
                insert into model_slot(tenant,kind,run_id,expires_at)
                values(?,?,?,timestampadd(second,120,current_timestamp(6)))""",tenant,kind,run);
        return true;
    }

    static void renew(Store s,String tenant,String run) {
        if (s.db.update("""
                update model_slot set expires_at=timestampadd(second,120,current_timestamp(6))
                where tenant=? and kind='RESEARCH' and run_id=? and expires_at>current_timestamp(6)""",tenant,run)!=1)
            throw conflict("模型执行名额已到期，请重新领取");
    }

    static void release(Store s,String tenant,String kind,String run) {
        s.db.update("delete from model_slot where tenant=? and kind=? and run_id=?",tenant,kind,run);
    }
}
