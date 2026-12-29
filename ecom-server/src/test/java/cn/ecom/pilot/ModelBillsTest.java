package cn.ecom.pilot;
import java.util.List;
import java.math.BigDecimal;
import static cn.ecom.pilot.ModelBills.*;
import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.Test;

class ModelBillsTest {
    @Test void twoSidedAndUnknown() {
        var local=List.of(new Local("a",20,5,BigDecimal.ONE,"SETTLED"),new Local("b",null,null,BigDecimal.TEN,"UNKNOWN"),
                new Local("c",10,5,BigDecimal.TEN,"SETTLED"),new Local("e",10,5,BigDecimal.TEN,"SETTLED"));
        var bill=List.of(new Entry("a",20,5,new BigDecimal("1.00")),new Entry("b",5,0,BigDecimal.ZERO),
                new Entry("d",10,5,BigDecimal.TEN),new Entry("e",20,9,BigDecimal.TEN));
        assertThat(compare(local,bill)).extracting(Difference::status).containsExactly("一致","待回执","仅系统","用量不符","仅供应商");
        assertThatThrownBy(()->compare(local,List.of(bill.getFirst(),bill.getFirst()))).hasMessageContaining("重复");
    }
}
