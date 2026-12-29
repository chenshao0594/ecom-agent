package cn.ecom.pilot;

import java.time.Instant;
import java.util.Map;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PublicationTimingTest {
    @Test void onlyConfirmedCountsWithTheOriginalStart() {
        var times=new LinkedHashMap<String,Instant>();
        var start=Instant.parse("2026-03-08T09:59:59Z");
        times.put("START",start);
        times.put("DELIVERED",start.plusMillis(250));
        times.put("PENDING",start.plusSeconds(60));
        times.put("APPROVED",start.plusSeconds(80));
        times.put("SENDING",start.plusSeconds(81));
        times.put("SUBMITTED",start.plusSeconds(85));
        assertThat(MerchantActions.timing(times)).containsEntry("research",250L).doesNotContainKeys("total","verification");
        times.put("CONFIRMED",start.plusSeconds(86500));
        times.put("REVIEWED",start.plusSeconds(180000));
        assertThat(MerchantActions.timing(times)).containsAllEntriesOf(Map.of("total",86500000L,"approval",20000L,
                "executionWait",1000L,"verification",86419000L,"preparation",59750L));
        times.remove("START");
        times.put("DELIVERED",start.plusSeconds(70));
        assertThat(MerchantActions.timing(times)).doesNotContainKeys("total","research","preparation");
    }
}
