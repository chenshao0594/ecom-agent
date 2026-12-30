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
    @Test void destinationCopyUsesTheSameRequirementsAsPublish() {
        assertThat(ListingRules.copyIssues("  ","")).hasSize(2);
        assertThat(ListingRules.copyIssues("a".repeat(256),"abc")).hasSize(1);
        assertThat(ListingRules.copyIssues("a".repeat(255),"b".repeat(10000))).isEmpty();
    }
    final ObjectMapper json=new ObjectMapper();
    @Test void registerRequiresExactStoreFilesAndUnexpiredIndependentRecord() throws Exception {
        var t=new ActionGateway.Target("a","us","US",ActionGateway.Kind.PUBLISH,ActionGateway.Mode.DEMO,"store","7901","8901");
        var proof=json.readTree("""
                {"certifications":[{"id":"2","expiration_date":"4102444800","files":[{"id":"demo-proof"}]}]}""");
        var ledger=CertificateRegister.fixture(json,t);
        var issues=new java.util.TreeSet<String>();
        var now=java.time.Instant.ofEpochSecond(1900000000L);
        assertThat(CertificateRegister.verify(ledger,t,proof,"5001",issues,now)).contains("DEMO-TEST-2");
        assertThat(issues).isEmpty();
        for (var broken:java.util.List.of("store","demo-proof","5001","4102444800","VALID","US")) {
            var changed=json.readTree(ledger.toString().replace(broken,"123"));
            CertificateRegister.verify(changed,t,proof,"5001",issues,now);
            assertThat(issues).as(broken).isNotEmpty();
            issues.clear();
        }
    }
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
