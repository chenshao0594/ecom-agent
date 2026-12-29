package cn.ecom.pilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.Test;

class ErpOrdersTest {
    @Test void approvalsBindToAccountAndOriginButNotTheRotatingSecret() {
        var cfg=new ObjectMapper().createObjectNode().put("enabled",true).put("accountId","remote")
                .put("token","hidden").put("origin","https://erp.example.com");
        var binding=ErpOrders.profile(cfg);
        assertThat(binding.toString()).doesNotContain("hidden");
        assertThat(ErpOrders.profile(cfg.put("token","rotated")).binding()).isEqualTo(binding.binding());
        assertThat(ErpOrders.profile(cfg.put("origin","https://vendor.example.com")).binding()).isNotEqualTo(binding.binding());
        for (String url:new String[]{"http://test","https://test/path","https://user@test","https://test?x=y"})
            assertThatThrownBy(()->ErpOrders.profile(cfg.put("origin",url))).hasMessageContaining("HTTPS");
    }
}
