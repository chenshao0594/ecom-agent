package cn.ecom.pilot;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static cn.ecom.pilot.AdExperiments.*;

class SpendReportTest {
    @Test void partialPeriodsAreNeverZeroFilled() {
        var today=LocalDate.parse("2026-02-01");
        var first=today.minusDays(1);
        var trial=new Trial(null,"p","1","s","click",first,today,"USD",BigDecimal.TEN,3,
                new Control(100,20,50,5,"split"),null,null);
        Map<String,Object> row=Map.of("spend",new BigDecimal("6.2"));
        var margin=new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(BigDecimal.TEN);
        var partial=spendReport(trial,Map.of(first,row),margin);
        assertThat(partial).doesNotContainKeys("total","difference","estimated");
        var complete=spendReport(trial,Map.of(first,row,today,row),margin);
        assertThat((BigDecimal)complete.get("difference")).isEqualByComparingTo("2.4");
        assertThat((BigDecimal)complete.get("estimated")).isEqualByComparingTo("87.6");
    }
}
