package cn.ecom.pilot;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.util.*;
import static cn.ecom.pilot.ActionGateway.*;
import static cn.ecom.pilot.Store.*;

/** Keep the approved attribute order, regardless of the platform's SKU or attribute order. */
@JsonInclude(JsonInclude.Include.NON_NULL)
record DraftVariants(@NotBlank @Pattern(regexp="[0-9]{1,40}") String attribute,
                     @NotNull @Size(min=2,max=20) List<@NotNull @Valid Row> rows,
                     @Size(max=2) List<@NotBlank @Pattern(regexp="[0-9]{1,40}") String> additionalAttributes) {
    DraftVariants(String attribute,List<Row> rows) { this(attribute,rows,null); }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Row(@NotBlank @Pattern(regexp="[a-zA-Z0-9._-]{1,50}") String sku,
               @NotBlank @Size(max=50) @Pattern(regexp="[^|\\p{Cntrl}]+") String value,
               @NotNull @Positive @Digits(integer=10,fraction=2) BigDecimal price,
               @Size(max=2) List<@NotBlank @Size(max=50) @Pattern(regexp="[^|\\p{Cntrl}]+") String> options) {
        Row(String sku,String value,BigDecimal price) { this(sku,value,price,null); }
    }
    static List<String> combine(String first,List<String> rest) {
        var values=new ArrayList<>(List.of(first));
        if (rest!=null) values.addAll(rest);
        return values;
    }
    void bind(Map<String,String> d) {
        var ids=combine(attribute,additionalAttributes);
        if (new HashSet<>(ids).size()!=ids.size()) throw bad("销售属性 ID 重复");
        var labels=new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        var skus=new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        var lines=new TreeMap<String,String>();
        for (var r:rows) {
            var values=combine(r.value,r.options);
            if (values.size()!=ids.size()) throw bad("请填齐每个 SKU 的属性值");
            String label=String.join("|",values.stream().map(String::strip).toList());
            if (!labels.add(label) || !skus.add(r.sku)) throw bad("商家 SKU 和规格组合均不能重复");
            lines.put(r.sku,label+"|"+money(r.price.toPlainString()));
        }
        if (rows.stream().noneMatch(r->r.sku.equals(d.get("sellerSku")) && r.price.compareTo(new BigDecimal(d.get("amount")))==0))
            throw bad("规格须含档案 SKU，且与草稿售价一致");
        d.put("attribute",String.join("|",ids));
        d.put("variants",canonical(lines));
    }
    static String canonical(Map<String,String> lines) {
        return String.join("\n",lines.entrySet().stream().map(e->e.getKey()+"|"+e.getValue()).toList());
    }
    private static Map<String,Object> sku(Map<String,String> d,String sku,String amount,String[] options) {
        var row=new TreeMap<String,Object>();
        row.put("seller_sku",sku);
        row.put("price",Map.of("amount",amount,"currency",d.get("currency")));
        row.put("inventory",Arrays.stream(d.get("warehouse").split("[|]"))
                .map(id->Map.of("warehouse_id",id,"quantity",0)).toList());
        if (options!=null) {
            String[] ids=d.get("attribute").split("[|]");
            var attrs=new ArrayList<Map<String,String>>();
            for (int i=0;i<ids.length;i++) attrs.add(Map.of("id",ids[i],"value_name",options[i]));
            row.put("sales_attributes",attrs);
        }
        return row;
    }
    static List<Map<String,Object>> items(Map<String,String> d) {
        if (!d.containsKey("variants")) return List.of(sku(d,d.get("sellerSku"),d.get("amount"),null));
        return Arrays.stream(d.get("variants").split("\n")).map(line->{
            String[] parts=line.split("[|]");
            return sku(d,parts[0],parts[parts.length-1],Arrays.copyOfRange(parts,1,parts.length-1));
        }).toList();
    }
    static JsonNode read(JsonNode items,Map<String,String> desired,Map<String,String> fields) {
        if (!items.isArray() || items.isEmpty() || items.size()>20) throw conflict("草稿规格数量不符");
        var platformIds=new HashSet<String>();
        for (var item:items) {
            var inventory=item.path("inventory");
            var missing=new HashSet<>(List.of(desired.get("warehouse").split("[|]")));
            if (!platformIds.add(field(item,"id")) || !inventory.isArray() || inventory.size()!=missing.size())
                throw conflict("请核对草稿每个 SKU 的仓库和零库存");
            for (var stock:inventory) {
                if (!missing.remove(field(stock,"warehouse_id")) || !"0".equals(field(stock,"quantity")))
                    throw conflict("请核对草稿每个 SKU 的仓库和零库存");
            }
        }
        fields.put("warehouse",desired.get("warehouse"));
        if (!desired.containsKey("variants")) {
            if (items.size()!=1) throw conflict("草稿规格数量不符");
            return items.get(0);
        }
        var lines=new TreeMap<String,String>();
        JsonNode primary=null;
        for (var item:items) {
            var attrs=item.path("sales_attributes");
            var price=item.path("price");
            var ids=Arrays.asList(desired.get("attribute").split("[|]"));
            if (!attrs.isArray() || attrs.size()!=ids.size() || !desired.get("currency").equals(field(price,"currency")))
                throw conflict("规格属性或币种不符");
            var values=new HashMap<String,String>();
            for (var attr:attrs) {
                String id=field(attr,"id"),label=field(attr,"value_name");
                if (!ids.contains(id) || label.contains("|") || label.chars().anyMatch(Character::isISOControl)
                        || values.put(id,label)!=null) throw conflict("规格属性不符或重复");
            }
            String sku=field(item,"seller_sku"),value=String.join("|",ids.stream().map(values::get).toList());
            if (!sku.matches("[a-zA-Z0-9._-]{1,50}")
                    || lines.put(sku,value+"|"+money(field(price,"sale_price")))!=null) throw conflict("平台 SKU 重复或无效");
            if (sku.equals(desired.get("sellerSku"))) primary=item;
        }
        if (primary==null) throw conflict("未找到档案 SKU");
        fields.put("attribute",desired.get("attribute"));
        fields.put("variants",canonical(lines));
        return primary;
    }
}
