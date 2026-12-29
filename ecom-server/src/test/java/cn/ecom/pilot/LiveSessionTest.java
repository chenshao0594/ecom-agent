package cn.ecom.pilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static cn.ecom.pilot.ShopAnalytics.*;

class LiveSessionTest {
    private ObjectNode session() throws Exception {
        return (ObjectNode)new ObjectMapper().readTree("""
            {"creator":{"open_id":"private-id","user_name":"private-author"},
             "start_time":"123","end_time":"321","traffic":{"views":130,"product_clicks":3,"product_impressions":90},
             "sales_performance":{"live_attributed_gmv":{"amount":"18.50","currency":"USD"},
               "live_attributed_sku_orders":1,"live_attributed_items_sold":2}}""");
    }

    @Test void separateAccountsShareLivePermissionsButNeverRoomIds() throws Exception {
        var node=session();
        node.put("id","private-room");
        node.putObject("interaction_performance").put("comments",3).put("likes",6);
        var marketing=metric(node,Kind.LIVE_MARKETING);
        var affiliate=metric(node,Kind.LIVE_AFFILIATE);
        assertThat(marketing).containsEntry("comments",3L).containsEntry("likes",6L);
        assertThat(marketing.toString()).doesNotContain("private");
        assertThat(affiliate).doesNotContainKeys("likes","comments","creator");
        assertThat(affiliate.get("id")).isNotEqualTo(marketing.get("id"));
        node.remove("id");
        assertThat(metric(node,Kind.LIVE_MARKETING)).isEqualTo(marketing);
        assertThatThrownBy(()->metric(node,Kind.LIVES)).hasMessageContaining("id");
        for (Kind kind:Kind.values()) if (kind.live()) {
            assertThat(kind.name().length()).isLessThanOrEqualTo(16);
            assertThat(kind.permission).isEqualTo("ecom:sync:live");
            assertThat(kind.imported()).isFalse();
        }
    }

    @Test void affiliateMayOmitMetricsButCannotSendInvalidCounts() throws Exception {
        var node=session();
        node.remove("traffic");
        assertThat(metric(node,Kind.LIVE_AFFILIATE)).containsEntry("orders",1L)
                .doesNotContainKeys("views","ctr","clicks","impressions","likes","comments");
        node.putObject("traffic").put("product_impressions",30).put("product_clicks",-1);
        assertThatThrownBy(()->metric(node,Kind.LIVE_AFFILIATE)).hasMessageContaining("product_clicks");
        assertThatThrownBy(()->metric(node,Kind.LIVE_MARKETING)).hasMessageContaining("likes");
        node.put("traffic","invalid");
        assertThatThrownBy(()->metric(node,Kind.LIVE_AFFILIATE)).hasMessageContaining("流量");
    }

    @Test void platformDateTimeDoesNotUseTheApplicationTimeZone() throws Exception {
        var node=session().put("start_time","2026-12-07 23:01:02").put("end_time","2026-12-08 01:59:29");
        assertThat(metric(node,Kind.LIVE_AFFILIATE)).containsEntry("end","2026-12-08 01:59:29");
        node.put("end_time","2026-12-07 20:00:00");
        assertThatThrownBy(()->metric(node,Kind.LIVE_AFFILIATE)).hasMessageContaining("时间");
    }
}
