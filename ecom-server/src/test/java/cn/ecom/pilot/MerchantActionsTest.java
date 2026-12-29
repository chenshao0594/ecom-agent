package cn.ecom.pilot;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static cn.ecom.pilot.ActionGateway.*;
import static cn.ecom.pilot.MerchantActions.*;

@SpringBootTest
@ActiveProfiles("test")
class MerchantActionsTest {
    @Autowired Store s;
    @Autowired MerchantActions actions;
    @MockitoBean ActionGateway gateway;
    String tenant,operator;
    Context admin,member;
    Target campaign;
    AtomicReference<String> budget;
    @BeforeEach void setup() {
        tenant=Store.id(); operator=Store.id();
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        for (var name:List.of(tenant,operator)) {
            TestIdentity.create(s,tenant,name,name.equals(tenant)?"ADMIN":"OPERATOR");
            s.db.update("insert into membership(tenant,login,role) values(?,?,?)",tenant,name,name.equals(tenant)?"ADMIN":"OPERATOR");
        }
        s.db.update("insert into shop(tenant,id,name,market,source_key,time_zone) values(?,'us','店铺','US','','UTC')",tenant);
        s.db.update("insert into member_shop values(?,?,'us')",tenant,operator);
        admin=new Context(tenant,"us",tenant); member=new Context(tenant,"us",operator);
        campaign=new Target(tenant,"us","US",Kind.AD_BUDGET,Mode.DEMO,"advertiser-"+tenant,"9001","");
        when(gateway.target(tenant,"us","US",Kind.AD_BUDGET,Mode.DEMO,"9001","")).thenReturn(campaign);
        budget=new AtomicReference<>("100");
        when(gateway.read(campaign)).thenAnswer(i->snapshot());
        when(gateway.submit(eq(campaign),anyMap(),anyString())).thenAnswer(i->{
            Map<String,String> d=i.getArgument(1);
            budget.set(d.get("amount")); return "platform-receipt";
        });
    }
    Observation snapshot() { return new Observation(Map.of("budgetMode","BUDGET_MODE_DAY","amount",budget.get(),"currency","USD"),"read-id"); }
    Proposal form(UUID key,int value) { return new Proposal(key,Kind.AD_BUDGET,Mode.DEMO,"9001",null,null,new BigDecimal(value),"USD",
            null,null,null,1440,"测试预算调整",null,null,null); }
    String apply(int value) { return actions.propose(member,form(UUID.randomUUID(),value)); }
    String state(String id) { return (String)actions.detail(admin,id).get("state"); }
    void approve(String id) { actions.decide(admin,id,"approve",new Decision(1,"核对预算与店铺")); }

    @Test void actionRecordsLinkToTheSourceWithoutInventingCompletionTime() {
        var log=new OperationUsage(s);
        String id=apply(123);
        var pending=s.json.valueToTree(log.actions(tenant,()->tenant,"us",0)).at("/rows/0");
        assertThat(pending.path("target").asText()).isEqualTo(id);
        assertThat(pending.path("elapsed_ms").isNumber()).isFalse();
        approve(id); actions.execute(member,id);
        var completed=s.json.valueToTree(log.actions(tenant,()->tenant,"us",0)).at("/rows/0");
        assertThat(completed.path("elapsed_ms").isNumber()).isTrue();
        assertThat(completed.path("outcome").asText()).isEqualTo("CONFIRMED");
    }

    @Test void staleApprovalAndDuplicateRequestsCannotSendChanges() {
        var key=UUID.randomUUID(); var original=form(key,150);
        String id=actions.propose(member,original);
        assertThat(actions.propose(member,original)).isEqualTo(id);
        assertThatThrownBy(()->actions.propose(member,form(key,160))).hasMessageContaining("另一份方案");
        assertThatThrownBy(()->actions.execute(member,id)).hasMessageContaining("审批");
        assertThatThrownBy(()->actions.decide(member,id,"approve",new Decision(1,"批准"))).hasMessageContaining("管理员");
        approve(id);budget.set("200");actions.execute(member,id);
        assertThat(state(id)).isEqualTo("STALE");
        verify(gateway,never()).submit(any(),anyMap(),anyString());
        var history=s.json.valueToTree(actions.detail(admin,id).get("events"));
        assertThat(history.get(2).at("/evidence/values/amount").asText()).isEqualTo("200");
    }
    @Test void losingExecutionPermissionDuringPlatformReadStopsSubmission() {
        String id=apply(150);approve(id);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(new org.springframework.mock.web.MockHttpServletRequest()));
        try {
            assertThat(s.rbac.has(tenant,operator,"ecom:action:execute")).isTrue();
            when(gateway.read(campaign)).thenAnswer(i->{
                s.db.update("""
                    delete from system_role_menu where tenant_id=? and menu_id in
                    (select id from system_menu where permission='ecom:action:execute')
                    """,new TenantService(s).idFor(tenant));
                return snapshot();
            });
            assertThatThrownBy(()->actions.execute(member,id)).hasMessageContaining("执行权限");
            verify(gateway,never()).submit(any(),anyMap(),anyString());
            assertThat(state(id)).isEqualTo("APPROVED");
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }
    @Test void resourceAndCommittedDispatchFenceTwoCallers() throws Exception {
        var a=apply(150);var b=apply(160);
        approve(a);
        assertThatThrownBy(()->approve(b)).hasMessageContaining("目标对象");
        var latch=new CountDownLatch(2);
        when(gateway.read(campaign)).thenAnswer(i->{ var old=snapshot(); latch.countDown(); if (!latch.await(5,TimeUnit.SECONDS)) throw new AssertionError("并发读取未到达"); return old; });
        try (var pool=Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->actions.execute(admin,a));
            var second=pool.submit(()->actions.execute(member,a));
            first.get(8,TimeUnit.SECONDS); second.get(8,TimeUnit.SECONDS);
        }
        assertThat(state(a)).isEqualTo("CONFIRMED");
        actions.execute(member,a);
        verify(gateway,times(1)).submit(eq(campaign),anyMap(),eq(a));
        actions.review(member,a,new Outcome(5,LocalDate.now(ZoneOffset.UTC),"昨日广告报表","观察期支出 42 美元，增量订单待跟踪"));
        assertThat(state(a)).isEqualTo("REVIEWED");
        approve(b);actions.execute(member,b);assertThat(state(b)).isEqualTo("STALE");
    }
    @Test void ambiguousWriteHoldsResourceUntilIndependentEvidenceAndNeverResends() {
        String id=apply(150);approve(id);
        when(gateway.submit(eq(campaign),anyMap(),eq(id))).thenAnswer(i->{budget.set("150");throw new RuntimeException("transport closed");});
        actions.execute(member,id);actions.execute(member,id);actions.verify(admin,id);
        assertThat(state(id)).isEqualTo("UNCERTAIN");
        verify(gateway,times(1)).submit(eq(campaign),anyMap(),eq(id));
        String other=apply(170);
        assertThatThrownBy(()->approve(other)).hasMessageContaining("目标对象");
        String csv=actions.export(admin,id,true).replace(",,\r\n",",CONFIRMED,ADS-200\r\n");
        var file=new org.springframework.mock.web.MockMultipartFile("file","回执.csv","text/csv",csv.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        int version=(int)actions.detail(admin,id).get("revision");
        var receipt=ActionReceipt.read(file);
        assertThatThrownBy(()->actions.receipt(member,id,version,receipt)).hasMessageContaining("管理员");
        actions.receipt(admin,id,version,receipt);
        assertThat(state(id)).isEqualTo("CONFIRMED");approve(other);
    }
    @Test void expiryRevocationAndCrashReleaseOnlyProvenUnsentActions() {
        String expired=apply(150);approve(expired);
        s.db.update("update merchant_action set expires_at=timestampadd(second,-1,current_timestamp(6)) where tenant=? and id=?",tenant,expired);
        actions.tick();assertThat(state(expired)).isEqualTo("EXPIRED");
        String revoked=apply(160);approve(revoked);
        s.db.update("update membership set active=false where tenant=? and login=?",tenant,operator);
        actions.execute(admin,revoked);assertThat(state(revoked)).isEqualTo("STALE");
        s.db.update("update membership set active=true where tenant=? and login=?",tenant,operator);
        String crashed=apply(180);approve(crashed);
        s.db.update("update merchant_action set state='SENDING',changed_at=timestampadd(minute,-5,current_timestamp(6)) where tenant=? and id=?",tenant,crashed);
        actions.tick();actions.execute(admin,crashed);
        assertThat(state(crashed)).isEqualTo("UNCERTAIN");
        verify(gateway,never()).submit(any(),anyMap(),anyString());
        assertThatThrownBy(()->actions.detail(new Context(Store.id(),"us",tenant),crashed)).hasMessageContaining("权限");
    }
    @Test void changingTheAuthorizedAccountInvalidatesTheApprovalWithoutSubmitting() {
        String id=apply(150); approve(id);
        doThrow(Store.conflict("账号已更换")).when(gateway).assertBinding(campaign);
        actions.execute(member,id);
        assertThat(state(id)).isEqualTo("STALE");
        verify(gateway,never()).submit(any(),anyMap(),anyString());
        doNothing().when(gateway).assertBinding(campaign);
        String replacement=apply(170); approve(replacement);
        assertThat(state(replacement)).isEqualTo("APPROVED");
    }
}
