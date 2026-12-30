package cn.ecom.pilot;

import org.springframework.mock.web.MockMultipartFile;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static cn.ecom.pilot.AdExperiments.*;

@SpringBootTest
@ActiveProfiles("test")
class AdContributionTest {
    @Autowired Store s;
    @Autowired AdContribution reports;
    @Autowired AdExperiments experiments;
    @Autowired Materials materials;
    private final String tenant=Store.id(),product=Store.id(),task=Store.id();
    private final LocalDate from=LocalDate.of(2025,3,9); // Los Angeles daylight saving transition.
    private final String original=Store.id();
    private final AdContribution.Assignment valid=new AdContribution.Assignment(List.of("P1","P2"),List.of("C1"),true);

    @BeforeEach void setup() {
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        TestIdentity.authenticate(TestIdentity.create(s,tenant,tenant,"ADMIN"));
        s.db.update("insert into membership(tenant,login,role) values (?,?,'ADMIN')",tenant,tenant);
        s.db.update("insert into shop(tenant,id,name,market,source_key) values (?,'us','店铺','US','')",tenant);
        s.db.update("""
            insert into task(tenant,id,owner_login,request_id,goal,shop_id,market,wanted,use_page,manual_review,status,message,reserved)
            values(?,?,?,?,'测试','us','US',1,false,false,'DELIVERED','',0)
            """,tenant,task,tenant,Store.id());
        s.db.update("""
            insert into product(tenant,id,shop_id,sku,spec,task_id,candidate) values(?,?,'us','A','M',?,'{}')
            """,tenant,product,task);
        experiment(original,"9001");
        s.db.update("""
            insert into platform_connection(tenant,id,shop_id,source_mode,remote_id,owner_login,enabled,scheduled,start_date)
            values(?,'conn','us','DEMO','123',?,true,false,?)
            """,tenant,tenant,from);
        spend(1,"America/Los_Angeles",60);
        sales("""
            P1,A,M,US,USD,2025-03-09,2025-03-10T00:00:00Z,100,4,3,2,20,1,1,0
            P2,A,M,US,USD,2025-03-09,2025-03-10T00:00:00Z,60,4,3,2,20,1,1,0
            C1,A,M,US,USD,2025-03-09,2025-03-10T00:00:00Z,40,4,3,2,0,1,1,0
            """);
    }

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    private void experiment(String id,String campaign) {
        var trial=new Trial(UUID.randomUUID(),product,campaign,"短视频","7 天",from,from,"USD",BigDecimal.TEN,7,
                new Control(100,2,50,1,"随机留出",true),null,null);
        var result=Map.of("timeZone","America/Los_Angeles","assessedOn","2025-03-20","pricing","");
        s.db.update("""
            insert into ad_experiment(tenant,shop_id,id,product_id,campaign_id,request_key,source_task,stage_revision,actor,inputs,result)
            values(?,'us',?,?,?,?,?,1,?,?,?)
            """,tenant,id,product,campaign,Store.id(),task,tenant,s.encode(trial),s.encode(result));
    }

    private void spend(int revision,String zone,int amount) {
        var payload=Map.of("currency","USD","zone",zone,
                "campaigns",Map.of("9001",Map.of("spend",amount),"9002",Map.of("spend",5)));
        s.db.update("""
            insert into campaign_report(tenant,connection_id,id,actor,advertiser,report_day,revision,payload,requests)
            values(?,'conn',?,?,'A123',?,?,?,'[]')
            """,tenant,Store.id(),tenant,from,revision,s.encode(payload));
    }

    private void sales(String data) {
        String csv="order_id,sku,spec,market,currency,order_date,revision_at,net_sales,product_cost,logistics,fees,ads,after_sale,quantity,refunded\n"+data;
        var file=new MockMultipartFile("file","sample.csv","text/csv",csv.getBytes(StandardCharsets.UTF_8));
        s.scoped(tenant,()->materials.upload(tenant,"us","SALES",file,tenant));
    }

    private AdContribution.Report preview(AdContribution.Assignment input) {
        return pending(original,input).report();
    }

    private AdContribution.Preview pending(String id,AdContribution.Assignment input) {
        return (AdContribution.Preview)reports.preview(tenant,"us",id,input,()->tenant);
    }

    private AdContribution.Archive save(String id,AdContribution.Assignment input,AdContribution.Preview preview) {
        var request=new AdContribution.Save(input,preview.revision(),preview.digest());
        return (AdContribution.Archive)reports.save(tenant,"us",id,request,()->tenant);
    }

    private AdContribution.Archive history(String id,Integer revision) {
        return (AdContribution.Archive)reports.history(tenant,"us",id,revision,()->tenant);
    }

    private AdContribution.Assignment roster(String csv) {
        return new AdContribution.Assignment(List.of(),List.of(),true,csv);
    }
    @Test void rosterIncludesNonBuyersAndOnlyItsDigestAndSalesSurvive() {
        List<String> rows=new ArrayList<>();
        for (int i=0;i<150;i++) rows.add(original+",anonymous_"+i+","+(i<100?"EXPOSED":"HOLDOUT")+","
                +switch(i){case 0->"P1";case 1->"P2";case 100->"C1";default->"";});
        String csv=AdRoster.HEADER+"\n"+String.join("\n",rows);
        var input=roster(csv);
        var draft=pending(original,input);
        assertThat(s.encode(draft)).doesNotContain("anonymous_");
        Collections.reverse(rows);
        var reverse=roster(AdRoster.HEADER+"\r\n"+String.join("\r\n",rows));
        assertThat(preview(reverse)).isEqualTo(draft.report());
        assertThatThrownBy(()->preview(roster(csv.replace("anonymous_100,","anonymous_0,")))).hasMessageContaining("重复");
        assertThatThrownBy(()->preview(roster(csv.replace(original,"another")))).hasMessageContaining("实验编号");
        assertThatThrownBy(()->preview(roster(csv.replace("anonymous_5,EXPOSED","anonymous_5,HOLDOUT")))).hasMessageContaining("人数");
        assertThatThrownBy(()->preview(roster(csv.replace(",C1",",P2")))).hasMessageContaining("重复");
        assertThatThrownBy(()->save(original,roster(csv.replace("anonymous_5,","renamed,")),draft)).hasMessageContaining("变更");
        var saved=save(original,input,draft);
        assertThat(saved.report().rosterDigest()).hasSize(64);
        assertThat(preview(valid)).isEqualTo(saved.report());
        var swapped=new AdContribution.Assignment(List.of("C1","P2"),List.of("P1"),true);
        assertThatThrownBy(()->preview(swapped)).hasMessageContaining("重新导入");
    }

    @Test void comparesAudienceScaledActualsAndDeductsPlatformSpendOnce() {
        var result=preview(valid);
        assertThat(result.exposed().allocatedAds()).isEqualByComparingTo("40");
        assertThat(result.exposed().beforeAds()).isEqualByComparingTo("140");
        assertThat(result.holdout().beforeAds()).isEqualByComparingTo("30");
        assertThat(result.scaledControl()).isEqualByComparingTo("60");
        assertThat(result.spendDifference()).isEqualByComparingTo("50");
        assertThat(result.estimatedContribution()).isEqualByComparingTo("20");
        assertThat(result.uncertain()).isTrue();
        sales("P1,A,M,US,USD,2025-03-09,2025-03-12T00:00:00Z,0,4,3,2,20,1,1,1\n");
        spend(2,"America/Los_Angeles",61);
        var corrected=preview(valid);
        assertThat(corrected.exposed().refunds()).isOne();
        assertThat(corrected.estimatedContribution()).isEqualByComparingTo("-81");
        assertThat(corrected.daily().getFirst().revision()).isEqualTo(2);
    }

    @Test void requiresCertifiedCompleteDistinctOrdersAndRefusesToUseSupersededLines() {
        assertThatThrownBy(()->preview(new AdContribution.Assignment(valid.exposed(),valid.holdout(),false))).hasMessageContaining("核对");
        assertThatThrownBy(()->preview(new AdContribution.Assignment(valid.exposed(),List.of("P2"),true))).hasMessageContaining("重复");
        assertThatThrownBy(()->preview(new AdContribution.Assignment(valid.exposed(),List.of(),true))).hasMessageContaining("人数");
        assertThatThrownBy(()->preview(new AdContribution.Assignment(valid.exposed(),List.of("unknown"),true))).hasMessageContaining("不可见");
        sales("P1,A,M,US,CAD,2025-03-09,2025-03-12T00:00:00Z,0,4,3,2,20,1,1,1\n");
        assertThatThrownBy(()->preview(valid)).hasMessageContaining("币种");
    }

    @Test void requiresCompleteReportsUnderOriginalTimeZone() {
        s.db.update("update platform_connection set enabled=false where tenant=?",tenant);
        assertThatThrownBy(()->preview(valid)).hasMessageContaining("补齐");
        s.db.update("update platform_connection set enabled=true where tenant=?",tenant);
        spend(2,"Asia/Shanghai",100);
        assertThatThrownBy(()->preview(valid)).hasMessageContaining("时区");
        s.db.update("update shop set time_zone='Asia/Shanghai' where tenant=?",tenant);
        assertThatThrownBy(()->preview(valid)).hasMessageContaining("重新登记");
    }

    @Test void guardsPreviewRevisionAndArchivesCorrectionsWithoutChangingOriginalEvidence() {
        assertThat(history(original,null).revision()).isZero();
        var initial=pending(original,valid);
        assertThat(save(original,valid,initial).revision()).isOne();
        assertThat(save(original,valid,initial).revision()).isOne();
        assertThat(history(original,null).current()).isTrue();
        var stale=pending(original,valid);
        var changedGroups=new AdContribution.Assignment(List.of("P1","C1"),List.of("P2"),true);
        var other=pending(original,changedGroups);
        sales("P1,A,M,US,USD,2025-03-09,2025-03-12T00:00:00Z,0,4,3,2,20,1,1,1\n");
        assertThat(history(original,null).current()).isFalse();
        assertThatThrownBy(()->save(original,valid,stale)).hasMessageContaining("重新复算");
        assertThatThrownBy(()->save(original,changedGroups,other)).hasMessageContaining("重新复算");
        var concurrent=pending(original,changedGroups);
        assertThat(save(original,valid,pending(original,valid)).revision()).isEqualTo(2);
        assertThatThrownBy(()->save(original,changedGroups,concurrent)).hasMessageContaining("其他成员");
        var originalReport=history(original,1);
        assertThat(history(original,null).current()).isTrue();
        assertThat(originalReport.current()).isFalse();
        assertThat(originalReport.latest()).isEqualTo(2);
        assertThat(originalReport.report().estimatedContribution()).isEqualByComparingTo("20");
        assertThat(history(original,null).report().estimatedContribution()).isEqualByComparingTo("-80");
        s.db.update("update shop set enabled=false where tenant=?",tenant);
        assertThatThrownBy(()->save(original,valid,initial)).hasMessageContaining("店铺已停用");
        assertThat(history(original,null).revision()).isEqualTo(2);
    }

    @Test void refusesCrossExperimentOrderAndSpendReuseAndRollsBackFailedCorrections() {
        save(original,valid,pending(original,valid));
        String sameCampaign=Store.id(),differentCampaign=Store.id();
        experiment(sameCampaign,"9001");
        experiment(differentCampaign,"9002");
        sales("""
            P3,A,M,US,USD,2025-03-09,2025-03-10T00:00:00Z,55,4,3,2,20,1,1,0
            P4,A,M,US,USD,2025-03-09,2025-03-10T00:00:00Z,75,4,3,2,20,1,1,0
            C2,A,M,US,USD,2025-03-09,2025-03-10T00:00:00Z,65,4,3,2,0,1,1,0
            """);
        var extra=new AdContribution.Assignment(List.of("P3","P4"),List.of("C2"),true);
        assertThatThrownBy(()->save(sameCampaign,extra,pending(sameCampaign,extra))).hasMessageContaining("占用");
        assertThat(history(sameCampaign,null).revision()).isZero();
        assertThatThrownBy(()->save(differentCampaign,valid,pending(differentCampaign,valid))).hasMessageContaining("占用");
        assertThat(save(differentCampaign,extra,pending(differentCampaign,extra)).revision()).isOne();
        assertThatThrownBy(()->save(original,extra,pending(original,extra))).hasMessageContaining("占用");
        assertThat(history(original,null).revision()).isOne();
        assertThatThrownBy(()->save(differentCampaign,valid,pending(differentCampaign,valid))).hasMessageContaining("占用");
    }

    @Test void separatesExperimentsByOriginalTimeZoneInComparison() {
        String another=Store.id();
        experiment(another,"9001");
        var result=Map.of("timeZone","Asia/Shanghai","assessedOn","2025-03-20","pricing","");
        s.db.update("update ad_experiment set result=? where tenant=? and id=?",s.encode(result),tenant,another);
        var groups=(List<?>)experiments.comparison(tenant,"us",product,()->tenant);
        assertThat(groups).hasSize(2);
        assertThatThrownBy(()->experiments.check(tenant,"us",another,()->tenant)).hasMessageContaining("时区");
    }
}
