package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static cn.ecom.pilot.Store.conflict;

/** Validate the existing seller draft. Listing requests update copy only. */
final class ListingRules {
    static List<String> copyIssues(String title,String description) {
        var issues=new ArrayList<String>();
        if (title.isBlank() || title.strip().length()>255) issues.add("草案标题须为 1 至 255 字");
        if (description.isBlank() || description.strip().length()>10000) issues.add("草案描述须为 1 至 10000 字");
        return issues;
    }

    static String draftCurrency(String market) {
        return switch (market) {
            case "US" -> "USD";
            case "GB" -> "GBP";
            case "DE","FR","ES","IT","IE" -> "EUR";
            default -> "";
        };
    }
    static String tree(String market) {
        return Set.of("US","DE","FR","IT","ES","IE","PL","NL","BE","AT","SG","MY","TH","VN","PH","ID").contains(market)?"v2":"v1";
    }
    static String leaf(JsonNode draft) {
        var chain=draft.path("category_chains");
        if (!chain.isArray() || chain.isEmpty()) throw conflict("平台草稿缺少类目");
        var leaf=chain.get(chain.size()-1);
        String id=leaf.path("id").asText("");
        if (!id.matches("[0-9]{1,40}") || !leaf.path("is_leaf").asBoolean(true)) throw conflict("请选择末级类目");
        return id;
    }
    private static boolean present(JsonNode n,String field) {
        return n.path(field).isValueNode() && !n.path(field).asText("").isBlank();
    }
    private static boolean file(JsonNode rows) {
        if (rows.isArray()) for (var f:rows) if (present(f,"uri") || present(f,"id")) return true;
        return false;
    }
    private static boolean positive(JsonNode n,String field) {
        String v=n.path(field).asText("");
        return v.matches("[0-9]{1,12}(\\.[0-9]{1,8})?") && new BigDecimal(v).signum()>0;
    }
    private static boolean matches(JsonNode attrs,String id,String value) {
        for (var field:attrs) if (id.equals(field.path("id").asText())) {
            if (value==null && (present(field,"value_id") || present(field,"value_name"))) return true;
            if (value!=null && value.equals(field.path("value_id").asText())) return true;
            for (var v:field.path("values")) {
                if (value==null ? present(v,"id") || present(v,"name") : value.equals(v.path("id").asText())) return true;
            }
        }
        return false;
    }
    private static boolean required(JsonNode rule,JsonNode product,Set<String> issues) {
        if (!rule.path("is_required").isBoolean() || !present(rule,"id")) throw conflict("平台类目规则缺少必填标记或编号");
        if (rule.path("is_required").booleanValue()) return true;
        if (rule.hasNonNull("requirement_conditions") && !rule.get("requirement_conditions").isArray())
            throw conflict("平台条件规则格式无效");
        for (var c:rule.path("requirement_conditions")) {
            if (!"VALUE_ID_MATCH".equals(c.path("condition_type").asText()) || !present(c,"attribute_id") || !present(c,"attribute_value_id")) {
                issues.add("需核实条件规则 "+rule.path("id").asText());
                continue;
            }
            String id=c.path("attribute_id").asText(),value=c.path("attribute_value_id").asText();
            if (matches(product.path("product_attributes"),id,value)) return true;
            for (var sku:product.path("skus")) if (matches(sku.path("sales_attributes"),id,value)) return true;
        }
        return false;
    }
    static Set<String> check(JsonNode p,JsonNode attrs,JsonNode rules) {
        return check(p,attrs,rules,Instant.now());
    }
    static Set<String> check(JsonNode p,JsonNode attrs,JsonNode rules,Instant now) {
        var issues=new TreeSet<String>();
        if (!attrs.path("attributes").isArray() || !rules.isObject() || rules.isEmpty()
                || rules.has("product_certifications") && !rules.path("product_certifications").isArray())
            throw conflict("平台未返回完整的类目规则，无法预检");
        for (String key:List.of("size_chart","package_dimension")) {
            if (rules.hasNonNull(key) && !rules.path(key).path("is_required").isBoolean())
                throw conflict("平台类目规则缺少必填标记 "+key);
        }
        if (!file(p.path("main_images"))) issues.add("补充主图");
        if (!p.path("skus").isArray() || p.path("skus").isEmpty()) issues.add("补充 SKU");
        for (var a:attrs.path("attributes")) if (required(a,p,issues)) {
            String id=a.path("id").asText(), label=a.path("name").asText(id);
            if ("SALES_PROPERTY".equals(a.path("type").asText())) {
                for (var sku:p.path("skus")) if (!matches(sku.path("sales_attributes"),id,null))
                    issues.add("规格 "+sku.path("id").asText()+" 缺少 "+label);
            } else if (!matches(p.path("product_attributes"),id,null)) issues.add("缺少属性 "+label);
        }
        for (var rule:rules.path("product_certifications")) {
            boolean mandatory=required(rule,p,issues);
            String label=rule.path("name").asText(rule.path("id").asText());
            var expiry=rule.path("expiration_date");
            if (rule.hasNonNull("expiration_date") && !expiry.path("is_required").isBoolean())
                throw conflict("平台未返回完整的资质有效期规则");
            boolean found=false;
            for (var proof:p.path("certifications")) {
                if (!rule.path("id").asText().equals(proof.path("id").asText())) continue;
                if (found) issues.add("重复资质 "+label);
                found=true;
                if (!file(proof.path("images")) && !file(proof.path("files"))) issues.add("缺少资质附件 "+label);
                if (!proof.hasNonNull("expiration_date")) {
                    if (expiry.path("is_required").asBoolean()) issues.add("缺少资质有效期 "+label);
                    continue;
                }
                String seconds=proof.get("expiration_date").asText();
                if (!seconds.matches("[0-9]{1,11}")) issues.add("资质有效期格式异常 "+label);
                else if (Long.parseLong(seconds)<=now.getEpochSecond()) issues.add("资质已到期 "+label);
            }
            if (mandatory && !found) issues.add("缺少资质 "+label);
        }
        if (rules.path("size_chart").path("is_required").asBoolean() && !present(p.path("size_chart"),"id")
                && !present(p.path("size_chart").path("image"),"uri")) issues.add("补充尺码表");
        if (rules.path("package_dimension").path("is_required").asBoolean()) {
            var box=p.path("package_dimensions");
            if (!positive(box,"length") || !positive(box,"width") || !positive(box,"height") || !present(box,"unit"))
                issues.add("核对包裹长宽高及单位");
        }
        return issues;
    }
}
