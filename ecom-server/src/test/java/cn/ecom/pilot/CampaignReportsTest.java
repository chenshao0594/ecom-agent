package cn.ecom.pilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class CampaignReportsTest {
    @Test void missingAndZeroAreDistinct() {
        var row=new ObjectMapper().createObjectNode().put("spend","12.5").put("impressions",0).put("clicks",0);
        var empty=CampaignReports.parse(row);
        assertThat(empty.cpc()).isNull();
        assertThat(empty.ctr()).isNull();
        var paid=CampaignReports.parse(row.put("impressions",12000).put("clicks",1000));
        assertThat(paid.ctr()).isEqualByComparingTo("8.33");
        assertThat(paid.cpc()).isEqualByComparingTo("0.0125");
        assertThatThrownBy(()->CampaignReports.parse(row.put("clicks","-1"))).hasMessageContaining("指标");
        row.remove("spend");
        assertThatThrownBy(()->CampaignReports.parse(row)).hasMessageContaining("缺少");
    }
}
