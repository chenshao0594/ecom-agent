package cn.ecom.pilot;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static cn.ecom.pilot.DraftVariants.Row;

class DraftVariantsTest {
    private final Row base=new Row("B","Blue",BigDecimal.TEN);
    private final Map<String,String> d=new TreeMap<>(Map.of("sellerSku","B","amount","10","warehouse","701","currency","GBP"));
    @Test void oneWarehouseAndNoStockForEverySku() {
        new DraftVariants("9",List.of(base,new Row("A","Red",BigDecimal.ONE))).bind(d);
        assertThat(d.get("variants")).isEqualTo("A|Red|1\nB|Blue|10");
        assertThat(DraftVariants.items(d)).hasSize(2).allSatisfy(row->
            assertThat(row.get("inventory")).isEqualTo(List.of(Map.of("warehouse_id","701","quantity",0))));
    }
    @Test void missingWrongWarehouseOrNonzeroStockCannotConfirmDraft() throws Exception {
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        var items=mapper.createArrayNode();
        var row=items.addObject().put("id","8123");
        assertThatThrownBy(()->DraftVariants.read(items,d,new TreeMap<>())).hasMessageContaining("仓库");
        var stock=row.putArray("inventory").addObject().put("warehouse_id","702").put("quantity",0);
        assertThatThrownBy(()->DraftVariants.read(items,d,new TreeMap<>())).hasMessageContaining("仓库");
        stock.put("warehouse_id","701").put("quantity",5);
        assertThatThrownBy(()->DraftVariants.read(items,d,new TreeMap<>())).hasMessageContaining("零库存");
        stock.put("quantity",0);
        assertThat(DraftVariants.read(items,d,new TreeMap<>())).isSameAs(row);
    }
    @Test void noDuplicateSkuValueOrDifferentAnchor() {
        for (var r:List.of(new Row("b","Red",BigDecimal.ONE),new Row("R","blue",BigDecimal.ONE)))
            assertThatThrownBy(()->new DraftVariants("9",List.of(base,r)).bind(d)).hasMessageContaining("重复");
        d.put("amount","20");
        assertThatThrownBy(()->new DraftVariants("9",List.of(base,new Row("R","Red",BigDecimal.ONE))).bind(d))
                .hasMessageContaining("档案");
    }
}
