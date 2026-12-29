package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.util.*;
import static cn.ecom.pilot.ActionGateway.*;
import static cn.ecom.pilot.Store.*;

/** One sales attribute, one warehouse. Canonical rows keep comparisons independent of response order. */
record DraftVariants(@NotBlank @Pattern(regexp="[0-9]{1,40}") String attribute,
                     @NotNull @Size(min=2,max=20) List<@NotNull @Valid Row> rows) {
    record Row(@NotBlank @Pattern(regexp="[a-zA-Z0-9._-]{1,50}") String sku,
               @NotBlank @Size(max=50) @Pattern(regexp="[^|\\p{Cntrl}]+") String value,
               @NotNull @Positive @Digits(integer=10,fraction=2) BigDecimal price) {}
    void bind(Map<String,String> d) {
        var labels=new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        var skus=new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        var lines=new TreeMap<String,String>();
        for (var r:rows) {
            if (!labels.add(r.value.strip()) || !skus.add(r.sku)) throw bad("商家 SKU 和规格值均不能重复");
            lines.put(r.sku,r.value.strip()+"|"+money(r.price.toPlainString()));
        }
        if (rows.stream().noneMatch(r->r.sku.equals(d.get("sellerSku")) && r.price.compareTo(new BigDecimal(d.get("amount")))==0))
            throw bad("规格须含档案 SKU，且与草稿售价一致");
        d.put("attribute",attribute);
        d.put("variants",canonical(lines));
    }
    static String canonical(Map<String,String> lines) {
        return String.join("\n",lines.entrySet().stream().map(e->e.getKey()+"|"+e.getValue()).toList());
    }
    private static Map<String,Object> sku(Map<String,String> d,String sku,String amount,String option) {
        var row=new TreeMap<String,Object>();
        row.put("seller_sku",sku);
        row.put("price",Map.of("amount",amount,"currency",d.get("currency")));
        row.put("inventory",List.of(Map.of("warehouse_id",d.get("warehouse"),"quantity",0)));
        if (option!=null) row.put("sales_attributes",List.of(Map.of("id",d.get("attribute"),"value_name",option)));
        return row;
    }
    static List<Map<String,Object>> items(Map<String,String> d) {
        if (!d.containsKey("variants")) return List.of(sku(d,d.get("sellerSku"),d.get("amount"),null));
        return Arrays.stream(d.get("variants").split("\n")).map(line->{
            String[] parts=line.split("[|]");
            return sku(d,parts[0],parts[2],parts[1]);
        }).toList();
    }
    static JsonNode read(JsonNode items,Map<String,String> desired,Map<String,String> fields) {
        if (!items.isArray() || items.isEmpty() || items.size()>20) throw conflict("草稿规格数量不符");
        var platformIds=new HashSet<String>();
        for (var item:items) {
            var inventory=item.path("inventory");
            if (!platformIds.add(field(item,"id")) || !inventory.isArray() || inventory.size()!=1 ||
                    !field(inventory.get(0),"warehouse_id").equals(desired.get("warehouse")) ||
                    !"0".equals(field(inventory.get(0),"quantity")))
                throw conflict("请核对草稿每个 SKU 的仓库和零库存");
        }
        if (!desired.containsKey("variants")) {
            if (items.size()!=1) throw conflict("草稿规格数量不符");
            return items.get(0);
        }
        var lines=new TreeMap<String,String>();
        JsonNode primary=null;
        for (var item:items) {
            var attrs=item.path("sales_attributes");
            var price=item.path("price");
            if (!attrs.isArray() || attrs.size()!=1 || !desired.get("attribute").equals(field(attrs.get(0),"id"))
                    || !desired.get("currency").equals(field(price,"currency"))) throw conflict("规格属性或币种不符");
            String sku=field(item,"seller_sku"),value=field(attrs.get(0),"value_name");
            if (sku.contains("|") || value.contains("|") || sku.lines().count()!=1 || value.lines().count()!=1
                    || lines.put(sku,value+"|"+money(field(price,"sale_price")))!=null) throw conflict("平台 SKU 重复或无效");
            if (sku.equals(desired.get("sellerSku"))) primary=item;
        }
        if (primary==null) throw conflict("未找到档案 SKU");
        fields.put("attribute",desired.get("attribute"));
        fields.put("variants",canonical(lines));
        return primary;
    }
}
