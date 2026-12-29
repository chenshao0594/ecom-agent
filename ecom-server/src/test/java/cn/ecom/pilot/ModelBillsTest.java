package cn.ecom.pilot;
import java.util.List;
import java.math.BigDecimal;
import static cn.ecom.pilot.ModelBills.*;
import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.Test;

class ModelBillsTest {
    @Test void projectCostRequiresIsolatedAndCompleteDailyBuckets() throws Exception {
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        var map=mapper.createObjectNode().put("a","proj_a");
        assertThat(ProjectCosts.project(map,"a")).isEqualTo("proj_a");
        assertThatThrownBy(()->ProjectCosts.project(map.put("b","proj_a"),"a")).hasMessageContaining("独占");
        var page=mapper.readTree("""
            {"data":[{"start_time":1767225600,"end_time":1767312000,"results":[{"project_id":"proj_a","amount":{"currency":"usd","value":0.013}}]}],"has_more":false}
            """);
        var month=java.time.YearMonth.of(2026,1);
        var days=new java.util.TreeMap<java.time.LocalDate,BigDecimal>();
        assertThatThrownBy(()->ProjectCosts.append(page,"proj_b",month,days)).hasMessageContaining("不匹配");
        ProjectCosts.append(page,"proj_a",month,days);
        assertThat(days.get(month.atDay(1))).isEqualByComparingTo("0.013");
        assertThatThrownBy(()->ProjectCosts.append(page,"proj_a",month,days)).hasMessageContaining("重复");
    }
    @Test void twoSidedAndUnknown() {
        var local=List.of(new Local("a",20,5,BigDecimal.ONE,"SETTLED"),new Local("b",null,null,BigDecimal.TEN,"UNKNOWN"),
                new Local("c",10,5,BigDecimal.TEN,"SETTLED"),new Local("e",10,5,BigDecimal.TEN,"SETTLED"));
        var bill=List.of(new Entry("a",20,5,new BigDecimal("1.00")),new Entry("b",5,0,BigDecimal.ZERO),
                new Entry("d",10,5,BigDecimal.TEN),new Entry("e",20,9,BigDecimal.TEN));
        assertThat(compare(local,bill)).extracting(Difference::status).containsExactly("一致","待回执","仅系统","用量不符","仅供应商");
        assertThatThrownBy(()->compare(local,List.of(bill.getFirst(),bill.getFirst()))).hasMessageContaining("重复");
    }
}
