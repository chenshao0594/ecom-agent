package cn.ecom.pilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ListingRulesTest {
    @Test void marketCurrencyRequiresExplicitSupport() {
        assertThat(ListingRules.draftCurrency("GB")).isEqualTo("GBP");
        assertThat(ListingRules.draftCurrency("FR")).isEqualTo("EUR");
        assertThat(ListingRules.draftCurrency("US")).isEqualTo("USD");
        assertThat(ListingRules.draftCurrency("ZZ")).isEmpty();
    }
    final ObjectMapper json=new ObjectMapper();
    @Test void checksConditionalProofAndEveryVariation() throws Exception {
        var p=json.readTree("""
             {"category_chains":[{"id":"1"},{"id":"5001"}],"main_images":[{"uri":"a"}],
              "product_attributes":[{"id":"8","values":[{"id":"2"}]}],
              "skus":[{"id":"11","sales_attributes":[{"id":"9","value_name":"L"}]},{"id":"12"}]}
             """);
        var attrs=json.readTree("""
             {"attributes":[{"id":"9","type":"SALES_PROPERTY","name":"尺码","is_required":true}]}
             """);
        var rules=json.readTree("""
             {"product_certifications":[{"id":"7","name":"证明","is_required":false,
                "requirement_conditions":[{"condition_type":"VALUE_ID_MATCH","attribute_id":"8","attribute_value_id":"2"}]}]}
             """);
        assertThat(ListingRules.leaf(p)).isEqualTo("5001");
        assertThat(ListingRules.check(p,attrs,rules)).containsExactlyInAnyOrder("规格 12 缺少 尺码","缺少资质 证明");
        var malformed=json.readTree("""
            {"attributes":[{"id":"7","is_required":false,"requirement_conditions":"unknown"}]}
            """);
        assertThatThrownBy(()->ListingRules.check(p,malformed,rules)).hasMessageContaining("条件规则");
        assertThatThrownBy(()->ListingRules.check(p,attrs,json.readTree("{\"size_chart\":{}}"))).hasMessageContaining("必填");
        assertThat(ListingRules.tree("US")).isEqualTo("v2");
        assertThat(ListingRules.tree("GB")).isEqualTo("v1");
        assertThatThrownBy(()->ListingRules.check(p,attrs,json.createObjectNode())).hasMessageContaining("完整");
        assertThatThrownBy(()->ListingRules.leaf(json.readTree("{\"category_chains\":[{\"id\":\"../\"}]}"))).hasMessageContaining("末级");
    }
    @Test void expirationUsesUtcSecondsAndRejectsMissingOrMalformedDates() throws Exception {
        var product=json.readTree("""
            {"main_images":[{"uri":"a"}],"skus":[{"id":"1"}],"certifications":[{"id":"42","files":[{"id":"file"}]}]}
            """);
        var rules=json.readTree("""
            {"product_certifications":[{"id":"42","is_required":true,"expiration_date":{"is_required":true}}]}
            """);
        var attrs=json.readTree("{\"attributes\":[]}");
        var now=java.time.Instant.parse("2026-01-01T00:00:00Z");
        var proof=(com.fasterxml.jackson.databind.node.ObjectNode)product.at("/certifications/0");
        assertThat(ListingRules.check(product,attrs,rules,now)).containsExactly("缺少资质有效期 42");
        proof.put("expiration_date",now.toEpochMilli());
        assertThat(ListingRules.check(product,attrs,rules,now)).containsExactly("资质有效期格式异常 42");
        proof.put("expiration_date",now.getEpochSecond());
        assertThat(ListingRules.check(product,attrs,rules,now)).containsExactly("资质已到期 42");
        proof.put("expiration_date",now.getEpochSecond()+1);
        assertThat(ListingRules.check(product,attrs,rules,now)).isEmpty();
    }
}
