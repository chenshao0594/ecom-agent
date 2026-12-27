package cn.ecom.pilot;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

@ActiveProfiles("test")
@SpringBootTest
class OperationsTest {
    @Autowired Store s;
    @Autowired Operations ops;
    @Autowired Materials materials;
    @Autowired Tasks tasks;

    String company() {
        String tenant=Store.id();
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        s.db.update("insert into account values (?,'test',false)",tenant);
        s.db.update("insert into membership(tenant,login,role) values (?,?,'ADMIN')",tenant,tenant);
        s.db.update("insert into shop(tenant,id,name,market,source_key) values (?,'us','店铺','US','')",tenant);
        return tenant;
    }
    String upload(String tenant,String kind,String csv) {
        var file=new MockMultipartFile("file","sample.csv","text/csv",csv.getBytes(StandardCharsets.UTF_8));
        return (String)s.scoped(tenant,()->materials.upload(tenant,"us",kind,file)).get("id");
    }
    private String product(String tenant) {
        String q=upload(tenant,"QUOTE","sku,name,spec,market,currency,purchase_currency,moq,valid_until,price,purchase,freight_low,freight_high,fees,after_sale,ad,target\nA,袋,M,US,USD,USD,1,2099-12-31,30,8,6,6,5,2,5,3");
        String e=upload(tenant,"EVIDENCE","sku,spec,market,source,collected_on,sample,demand,competitor,complaint\nA,M,US,样例,2026-01-01,6,分层,软包,拉链");
        s.scoped(tenant,()->tasks.create(tenant,tenant,new Tasks.Request(UUID.randomUUID(),"选品","us",1,q,e,false,false)));
        var job=tasks.claim(tenant);
        s.scoped(tenant,()->{ tasks.finish(tenant,job.task(),job.run(),new Tasks.Result("规则",List.of(new Tasks.Pick(2,"确定规格")))); return null; });
        return (String)s.scoped(tenant,()->ops.products(tenant)).getFirst().get("id");
    }
    static final String HEADER="order_id,sku,market,currency,order_date,revision_at,net_sales,product_cost,logistics,fees,ads,after_sale,quantity\n";

    @Test void snapshotsKeepOriginalPredictionAndKnownOrdersAcrossLateRefundsAndTenants() {
        String tenant=company(), other=company();
        String product=product(tenant);
        var end=LocalDate.now(ZoneId.of("America/Los_Angeles")).minusDays(1);
        String first="O1,A,US,USD,"+end+","+end+"T08:00:00Z,60,16,12,10,10,4,2";
        upload(tenant,"SALES",HEADER+first);
        Instant before=Instant.now();
        s.scoped(tenant,()->{
            ops.review(tenant,product,tenant,new Operations.Review(end,"核对样例",end.minusDays(13),new BigDecimal("10"),new BigDecimal("3")));
            return null;
        });
        ops.due(tenant);
        var saved=s.scoped(tenant,()->s.one("select result from review where tenant=? and product_id=?",tenant,product).get("result").toString());
        var snapshot=s.json.valueToTree(s.decode(saved,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
        assertThat(snapshot.at("/actual/0/perUnitProfit").decimalValue()).isEqualByComparingTo("4");
        assertThat(snapshot.at("/tracking/remaining").decimalValue()).isEqualByComparingTo("0");
        assertThat(snapshot.at("/prediction/candidate/forecast/profitLow").decimalValue()).isEqualByComparingTo("4");
        assertThat(snapshot.at("/tracking/alerts/0").asText()).contains("已达预算");
        String refund=first.replace("08:00","09:00").replace(",60,16",",52,16");
        upload(tenant,"SALES",HEADER+refund);
        ops.due(tenant);
        s.scoped(tenant,()->{
            assertThat(s.one("select result from review where tenant=? and product_id=?",tenant,product).get("result")).isEqualTo(saved);
            assertThat((BigDecimal)ops.metrics("us","A",before,end,end).getFirst().get("profit")).isEqualByComparingTo("8");
            assertThat((BigDecimal)ops.metrics("us","A",Instant.now(),end,end).getFirst().get("profit")).isEqualByComparingTo("0");
            return null;
        });
        s.scoped(other,()->{
            assertThat(ops.products(other)).isEmpty();
            assertThat(ops.metrics("us","A",Instant.now(),end,end)).isEmpty();
            assertThatThrownBy(()->ops.draft(other,product,new Operations.Draft("x","y",""))).hasMessageContaining("资源不存在");
            return null;
        });
    }
    @Test void differentSpecsOfOneSkuDoNotReuseUnassignedOrderLines() {
        String tenant=company(), product=product(tenant);
        var end=LocalDate.now(ZoneId.of("America/Los_Angeles")).minusDays(1);
        s.scoped(tenant,()->{
            s.db.update("""
                insert into product(tenant,id,shop_id,sku,spec,task_id,candidate)
                select tenant,?,shop_id,sku,'L',task_id,candidate from product where tenant=? and id=?
                """,Store.id(),tenant,product);
            ops.review(tenant,product,tenant,new Operations.Review(end,"只归属于 M 规格",end.minusDays(13),new BigDecimal("100"),new BigDecimal("3")));
            return null;
        });
        String row=",A,US,USD,"+end+","+end+"T08:00:00Z,30,8,6,5,5,2,1";
        upload(tenant,"SALES",HEADER.strip()+",spec\nO1"+row+",M\nO2"+row+",L\nO3"+row+",");
        ops.due(tenant);
        s.scoped(tenant,()->{
            var result=s.json.valueToTree(s.decode(s.one("select result from review where tenant=? and product_id=?",tenant,product).get("result"),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
            assertThat(result.at("/actual/0/orders").asInt()).isEqualTo(1);
            assertThat(ops.metrics("us","",Instant.now(),end,end).getFirst().get("orders")).isEqualTo(3L);
            return null;
        });
    }
    @Test void conflictingOrderRevisionRollsBackItsEntireBatch() {
        String tenant=company();
        String line="O1,A,US,USD,2025-01-01,2025-01-05T00:00:00Z,30,8,6,5,5,2,1";
        var first=upload(tenant,"SALES",HEADER+line);
        assertThat(upload(tenant,"SALES",HEADER+line)).isEqualTo(first);
        assertThatThrownBy(()->upload(tenant,"SALES",HEADER+line.replace("O1","O2")+"\n"+line.replace(",30,8",",12,8")))
                .hasMessageContaining("同一修订时间");
        assertThat(s.db.queryForObject("select count(*) from material where tenant=?",Integer.class,tenant)).isEqualTo(1);
        assertThat(s.db.queryForObject("select count(*) from order_revision where tenant=?",Integer.class,tenant)).isEqualTo(1);
    }
}
