package cn.ecom.pilot;

import java.nio.file.Path;
import java.util.*;
import java.io.*;
import java.net.http.*;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class SystemAlertsTest {
    @Autowired Store s;
    @Autowired AdminAuthService auth;
    AlertDuty duty;
    @Autowired TenantService tenants;
    @TempDir Path directory;
    final String tenant=Store.id();
    private SystemAlerts alerts;
    @BeforeEach void init() {
        duty=new AlertDuty(s,auth);
        s.db.update("insert into workspace(id,name) values (?,?)",tenant,tenant);
        s.db.update("""
            insert into research_policy(tenant,revision,engine,model_name,input_rate,output_rate,month_limit,call_limit,actor)
            values(?,1,'REPLAY','test',1,1,1,1,'tester')""",tenant);
        s.db.update("""
            insert into model_trial(tenant,run_id,revision,engine,month_key,actor,cost,meter_state)
            values(?,'trial',1,'REPLAY','2026-01','tester',0.1,'UNKNOWN')""",tenant);
        alerts=new SystemAlerts(s,new OpsEndpoints(s,directory.toString(),"",""),duty);
    }
    @SuppressWarnings("unchecked")
    List<Map<String,Object>> events(boolean history) {
        return (List<Map<String,Object>>)alerts.list(tenant,history,0).get("rows");
    }
    void recover() {s.db.update("update model_trial set meter_state='SETTLED' where tenant=?",tenant);}

    @Test void slotIsNotAnIncidentAndAcknowledgementDoesNotResolveTheCause() {
        s.db.update("""
            insert into model_slot(tenant,kind,run_id,expires_at)
            values(?,'TRIAL','trial',timestampadd(minute,1,current_timestamp(6)))""",tenant);
        alerts.tick();
        assertThat(events(true)).isEmpty();
        ModelCapacity.release(s,tenant,"TRIAL","trial");
        alerts.refresh(()->"tester");
        alerts.tick();
        assertThat(events(true)).hasSize(1);
        var open=events(false).getFirst();
        String id=(String)open.get("id");
        assertThat(open).containsEntry("category","METER_TEST").containsEntry("delivery","DISABLED");
        var note=new SystemAlerts.Ack("查对账单");
        alerts.acknowledge(id,note,()->"tester");
        assertThatThrownBy(()->alerts.acknowledge(id,note,()->"other")).isInstanceOf(ResponseStatusException.class);
        assertThat(events(false).getFirst()).containsEntry("actor","tester");
        recover();
        alerts.tick();
        assertThat(events(false)).isEmpty();
        var history=events(true);
        assertThat(history).hasSize(2);
        var current=history.stream().filter(e->Boolean.TRUE.equals(e.get("is_current"))).findFirst().orElseThrow();
        assertThat(current).containsEntry("revision",2).containsEntry("amount",0L);
        assertThatThrownBy(()->alerts.acknowledge((String)current.get("id"),note,()->"tester"))
                .isInstanceOf(ResponseStatusException.class);
    }

    private AlertDelivery begin() {
        var demo=new OpsEndpoints(s,directory.toString(),"demo","secret") {
            @Override HttpResponse<InputStream> send(HttpRequest req) {
                assertThat(req.headers().firstValue("Idempotency-Key")).isPresent();
                assertThat(req.uri().toString()).isEqualTo("http://ops-demo:8091/alerts");
                @SuppressWarnings("unchecked") HttpResponse<InputStream> receipt=mock(HttpResponse.class);
                when(receipt.statusCode()).thenReturn(202);
                when(receipt.body()).thenReturn(InputStream.nullInputStream());
                return receipt;
            }
        };
        // Other tests share the in-memory database. Only this tenant should need delivery.
        recover();
        alerts.tick();
        s.db.update("update model_trial set meter_state='UNKNOWN' where tenant=?",tenant);
        alerts=new SystemAlerts(s,demo,duty);
        alerts.tick();
        return new AlertDelivery(s,demo);
    }

    private String handler(String prefix) {
        String name=prefix+tenant.substring(0,8);
        tenants.createUser(TenantService.PLATFORM,name,"disabled-in-test",false,"PLATFORM");
        return name;
    }

    @Test void newIncidentsUseLatestPolicyButEscalationKeepsOriginalResponders() {
        String a=handler("a"),b=handler("b");
        var category=AlertDuty.Category.METER_TEST;
        var change=new AlertDuty.Change(tenant,category,0,true,a,b,5);
        duty.publish(change,()->"boss");
        assertThatThrownBy(()->duty.publish(change,()->"other")).hasMessageContaining("变更");
        alerts.tick();
        var first=events(false).getFirst();
        assertThat(first).containsEntry("assignee",a).containsEntry("duty_state","AUTO").containsEntry("duty_revision",1);
        duty.publish(new AlertDuty.Change(tenant,category,1,false,null,null,0),()->"other");
        s.db.update("update system_alert set respond_by=current_timestamp(6) where id=?",first.get("id"));
        alerts.tick();
        alerts.tick();
        var transferred=events(false).getFirst();
        assertThat(transferred).containsEntry("assignee",b).containsEntry("duty_state","TRANSFERRED")
                .containsEntry("duty_revision",1).containsEntry("escalated_version",1).containsEntry("revision",2);
        alerts.acknowledge((String)transferred.get("id"),new SystemAlerts.Ack("接手",1),()->b);
        recover();
        alerts.tick();
        s.db.update("update model_trial set meter_state='UNKNOWN' where tenant=?",tenant);
        alerts.tick();
        assertThat(events(false).getFirst()).containsEntry("assignee",null).containsEntry("duty_revision",null);
        recover();
        alerts.tick();
    }

    @Test void disabledHandlersNeverReceiveNewIncidentsOrHandoffs() {
        String a=handler("first"),b=handler("second");
        var category=AlertDuty.Category.METER_TEST;
        assertThatThrownBy(()->duty.publish(new AlertDuty.Change(tenant,category,0,true,a,a,5),()->"boss"))
                .hasMessageContaining("同一个人");
        duty.publish(new AlertDuty.Change(tenant,category,0,true,a,b,5),()->"boss");
        alerts.tick();
        s.db.update("update system_users set status=1 where tenant_id=1 and username in (?,?)",a,b);
        s.db.update("update system_alert set respond_by=current_timestamp(6) where tenant=?",tenant);
        alerts.tick();
        assertThat(events(false).getFirst()).containsEntry("duty_state","BACKUP_UNAVAILABLE").containsEntry("assignee",a);
        recover();
        alerts.tick();
        s.db.update("update model_trial set meter_state='UNKNOWN' where tenant=?",tenant);
        alerts.tick();
        assertThat(events(false).getFirst()).containsEntry("duty_state","UNAVAILABLE").containsEntry("assignee",null);
        recover();
        alerts.tick();
    }

    @Test void assignedIncidentEscalatesOnceAndFencesOldAcknowledgementAndDelivery() {
        var sender=begin();
        String login="ops"+tenant.substring(0,8);
        tenants.createUser(TenantService.PLATFORM,login,"disabled-in-test",false,"PLATFORM");
        var old=sender.claim();
        String id=old.event().id();
        var duty=new SystemAlerts.Assignment(login,30,0);
        assertThatThrownBy(()->alerts.assign(id,new SystemAlerts.Assignment("no-handler",5,0),()->"boss"))
                .hasMessageContaining("平台账号");
        alerts.assign(id,duty,()->"boss");
        assertThatThrownBy(()->alerts.assign(id,duty,()->"second")).hasMessageContaining("刷新");
        assertThatThrownBy(()->alerts.acknowledge(id,new SystemAlerts.Ack("旧状态"),()->"boss")).hasMessageContaining("刷新");
        alerts.tick();
        assertThat(events(false).getFirst()).containsEntry("assignment_version",1).containsEntry("assignee",login);
        s.db.update("update system_alert set respond_by=current_timestamp(6) where id=?",id);
        assertThatThrownBy(()->alerts.acknowledge(id,new SystemAlerts.Ack("刚超时",1),()->login)).hasMessageContaining("超时");
        alerts.tick();
        alerts.tick();
        var current=events(false).getFirst();
        assertThat(current).containsEntry("revision",old.event().revision()+1).containsEntry("escalated_version",1)
                .containsEntry("assignee",login).containsEntry("assigned_by","boss");
        assertThat(sender.complete(old,202)).isFalse();
        var escalated=sender.claim();
        assertThat(escalated.event().escalated()).isTrue();
        assertThat(s.encode(escalated.event())).doesNotContain(login,"boss","assignee");
        assertThat(sender.complete(escalated,202)).isTrue();
        String latest=escalated.event().id();
        alerts.assign(latest,new SystemAlerts.Assignment(login,5,1),()->"boss");
        alerts.acknowledge(latest,new SystemAlerts.Ack("开始核对",2),()->login);
        s.db.update("update system_alert set respond_by=current_timestamp(6) where id=?",latest);
        alerts.tick();
        assertThat(events(false).getFirst()).containsEntry("id",latest).containsEntry("actor",login);
        recover();
        alerts.tick();
        var cleared=sender.claim();
        assertThat(cleared.event().amount()).isZero();
        assertThat(s.encode(cleared.event())).doesNotContain("escalated");
        sender.complete(cleared,202);
    }

    @Test void onlyTheCurrentLeaseCanCompleteAndARecoveryFencesLateResponses() {
        var sender=begin();
        var first=sender.claim();
        assertThat(first.event().tenant()).isEqualTo(tenant);
        assertThat(sender.claim()).isNull();
        String id=first.event().id();
        s.db.update("update system_alert set due_at=current_timestamp(6) where id=?",id);
        var next=sender.claim();
        assertThat(next.event()).isEqualTo(first.event());
        assertThat(sender.complete(first,202)).isFalse();
        assertThat(sender.complete(next,429)).isTrue();
        assertThat(sender.claim()).isNull();
        s.db.update("update system_alert set due_at=current_timestamp(6) where id=?",id);
        var third=sender.claim();
        assertThat(sender.complete(third,503)).isTrue();
        assertThat(events(false).getFirst()).containsEntry("attempts",3).containsEntry("delivery","FAILED");
        sender.retry(id,()->"tester");
        var last=sender.claim();
        recover();
        alerts.tick();
        assertThat(sender.complete(last,202)).isFalse();
        assertThatThrownBy(()->sender.retry(id,()->"tester")).isInstanceOf(ResponseStatusException.class);
        var recovery=sender.claim();
        assertThat(recovery.event().amount()).isZero();
        assertThat(sender.post(recovery.event(),"wrong")).isEqualTo(-1);
        assertThat(sender.complete(recovery,sender.post(recovery.event(),recovery.destination()))).isTrue();
        assertThat(events(false)).isEmpty();
        assertThat(sender.claim()).isNull();
    }

    @Test void authorizationFailureIsTerminalAndNeverReroutes() {
        var sender=begin();
        var lease=sender.claim();
        assertThat(sender.complete(lease,401)).isTrue();
        assertThat(events(false).getFirst()).containsEntry("delivery","FAILED").containsEntry("attempts",1);
        s.db.update("update system_alert set destination=? where id=?","a".repeat(64),lease.event().id());
        assertThatThrownBy(()->sender.retry(lease.event().id(),()->"tester")).isInstanceOf(ResponseStatusException.class);
        recover();
        new SystemAlerts(s,new OpsEndpoints(s,directory.toString(),"",""),duty).tick();
    }

    @Test void replacingOneMissingReceiptClearsOldAcknowledgementAndPermitsFirstDelivery() {
        alerts.tick();
        String previous=(String)events(false).getFirst().get("id");
        var note=new SystemAlerts.Ack("已跟进");
        alerts.acknowledge(previous,note,()->"operator");
        recover();
        s.db.update("""
            insert into model_trial(tenant,run_id,revision,engine,month_key,actor,cost,meter_state)
            values(?,'next',1,'REPLAY','2026-01','tester',0.1,'UNKNOWN')""",tenant);
        alerts.tick();
        var row=events(false).getFirst();
        assertThat(row).containsEntry("revision",2).containsEntry("amount",1L).containsEntry("ack_at",null);
        assertThatThrownBy(()->alerts.acknowledge(previous,note,()->"operator")).isInstanceOf(ResponseStatusException.class);
        var sender=new AlertDelivery(s,new OpsEndpoints(s,directory.toString(),"demo","key"));
        assertThatThrownBy(()->sender.retry(previous,()->"operator")).isInstanceOf(ResponseStatusException.class);
        sender.retry((String)row.get("id"),()->"operator");
        assertThat(events(false).getFirst()).containsEntry("delivery","PENDING");
        recover();
        alerts.tick();
    }
}
