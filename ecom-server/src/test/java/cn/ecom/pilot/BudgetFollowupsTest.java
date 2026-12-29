package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static cn.ecom.pilot.AdExperiments.*;

@SpringBootTest
@ActiveProfiles("test")
class BudgetFollowupsTest {
    @Autowired Store s;
    @Autowired BudgetFollowups reports;
    private final String tenant=Store.id(),product=Store.id(),task=Store.id();
    private final LocalDate from=LocalDate.of(2025,3,9); // Los Angeles daylight saving transition.
    private String original;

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
        original=sample(from.minusDays(4),100,"USD",1);
        confirm("2025-03-09T04:00:00Z","演示广告主");
    }
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    private String sample(LocalDate day,int orders,String currency,int revision) {
        var trial=new Trial(UUID.randomUUID(),product,"9001","短视频","7 天",day,day.plusDays(1),currency,
                BigDecimal.TEN,orders,new Control(1000,orders,1000,20,"随机留出",true),null,null);
        var report=Map.of("timeZone","America/Los_Angeles","assessedOn","2025-03-20","validUntil","2025-04-30",
                "pricing","","incremental",orders-20,"incrementalContribution",(orders-20)*9-10,
                "liftInterval",AdLift.interval(trial.control()));
        var id=Store.id();
        s.db.update("""
            insert into ad_experiment(tenant,shop_id,id,product_id,campaign_id,request_key,source_task,stage_revision,actor,inputs,result)
            values(?,'us',?,?,'9001',?,?,?,?,?,?)
            """,tenant,id,product,Store.id(),task,revision,tenant,s.encode(trial),s.encode(report));
        return id;
    }

    private void confirm(String instant,String account) {
        var id=Store.id();
        var before=Map.of("values",Map.of("amount","105"));
        var proposal=Map.of("experimentId",original,"amount","95","currency","USD");
        s.db.update("""
            insert into merchant_action(tenant,id,shop_id,request_key,request_hash,kind,source_mode,account_id,object_id,sku_id,product_id,
            reason,requester,expires_at,state,revision,before_data,proposed)
            values(?,?,'us',?,?,'AD_BUDGET','DEMO',?,'9001','',?,'试验',?,current_timestamp(6),'REVIEWED',3,?,?)
            """,tenant,id,Store.id(),Store.id(),account,product,tenant,s.encode(before),s.encode(proposal));
        int rev=0;
        for (var state:List.of("SENDING","CONFIRMED")) {
            s.db.update("""
                insert into merchant_action_event(tenant,action_id,revision,state,actor,note,evidence,created_at)
                values(?,?,?,?,?,'核验','{}',?)
                """,tenant,id,++rev,state,tenant,Timestamp.from(Instant.parse(instant)));
        }
    }
    private JsonNode result() {
        return s.json.valueToTree(reports.read(tenant,"us",original,()->tenant)).get(0);
    }

    @Test void comparisonUsesFirstConfirmedDayAndNeverUsesOtherCurrencyOrStage() {
        sample(from,115,"GBP",1);
        sample(from,115,"USD",2);
        sample(from.minusDays(1),115,"USD",1);
        assertThat(result().has("after")).isFalse();
        String after=sample(from,120,"USD",1);
        var row=result();
        assertThat(row.path("confirmed").asText()).isEqualTo("2025-03-08");
        assertThat(row.path("from").asText()).isEqualTo("2025-03-09");
        assertThat(row.path("to").asText()).isEqualTo("2025-03-10");
        assertThat(row.at("/after/id").asText()).isEqualTo(after);
        assertThat(row.path("contributionChange").asInt()).isEqualTo(180);
        sample(from,125,"USD",1);
        assertThat(result().has("contributionChange")).isFalse();
    }

    @Test void anotherBudgetChangeOrUncertainLiftWithholdsContribution() {
        sample(from,21,"USD",1);
        var uncertain=result();
        assertThat(uncertain.has("after")).isTrue();
        assertThat(uncertain.has("contributionChange")).isFalse();
        confirm("2025-03-10T03:00:00Z","演示广告主");
        // Inspect the original action, now second in descending submission order.
        var first=s.json.valueToTree(reports.read(tenant,"us",original,()->tenant)).get(1);
        assertThat(first.path("message").asText()).contains("仅调整一次");
        assertThat(first.has("after")).isFalse();
    }
}
