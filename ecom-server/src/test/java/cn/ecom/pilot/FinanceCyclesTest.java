package cn.ecom.pilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import static org.assertj.core.api.Assertions.*;

class FinanceCyclesTest {
    @Test void keepsSignedAmountsAndUsesHalfOpenUtcWindow() {
        var day=LocalDate.parse("2026-01-01");
        var item=new ObjectMapper().createObjectNode().put("id","123").put("payment_status","PROCESSING")
                .put("statement_time",1767225600).put("currency","USD").put("settlement_amount","-32.00");
        var r=FinanceCycles.statement(item,day,day);
        assertThat(r.payment()).isNull();
        assertThat(r.net()).isEqualByComparingTo("-32");
        assertThatThrownBy(()->FinanceCycles.statement(item,day.minusDays(1),day.minusDays(1))).hasMessageContaining("范围外");
        assertThatThrownBy(()->FinanceCycles.statement(item.put("settlement_amount","1e3"),day,day)).hasMessageContaining("金额");
    }
}
