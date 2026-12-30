package cn.ecom.pilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static cn.ecom.pilot.ShopAnalytics.*;

class ShopAnalyticsTest {
    @Test void aVideoLinkedToTwoProductsCountsOnceWithoutExposingCreatorContact() throws Exception {
        var item=new ObjectMapper().readTree("""
            {"id":"V1","views":123,"gmv":{"amount":"125.50","currency":"USD"},"product_impressions":100,
             "product_clicks":10,"items_sold":4,"sku_orders":3,"products":[{"id":"1"},{"id":"2"}],
             "creator":{"creator_id":"A","open_id":"hidden","nick_name":"private"}}""");
        var row=metric(item,Kind.VIDEOS);
        assertThat(row.toString()).doesNotContain("hidden","private");
        assertThat(creators(java.util.List.of(row)).getFirst().gmv()).isEqualByComparingTo("125.50");
        row.remove("creator");
        assertThat(creators(java.util.List.of(row))).isEmpty();
    }
    @Test void skuUsesExactProductStringAndPreservesUnknownUnits() throws Exception {
        var sku=(com.fasterxml.jackson.databind.node.ObjectNode)new ObjectMapper().readTree("""
          {"product_id":1731952477466955800,"product_id_string":"1731952477466955784","sku_id":"1731952477466955790",
           "gmv":{"amount":"125.50","currency":"USD"},"gross_sales":{"amount":"119","currency":"USD"},"sku_orders":1}""");
        assertThat(metric(sku,Kind.SKUS)).containsEntry("id","1731952477466955790")
                .containsEntry("product","1731952477466955784").containsEntry("orders",1L).doesNotContainKey("items");
        ((com.fasterxml.jackson.databind.node.ObjectNode)sku.get("gross_sales")).put("currency","GBP");
        assertThatThrownBy(()->metric(sku,Kind.SKUS)).hasMessageContaining("币种");
        sku.remove("gross_sales");
        sku.put("sku_id","011");
        assertThatThrownBy(()->metric(sku,Kind.SKUS)).hasMessageContaining("编号");
    }
    @Test void nextMorningTracksDaylightSavingInShopTime() {
        var day=java.time.LocalDate.of(2026,3,5);
        var before=AnalyticsSchedules.next(day,"America/Los_Angeles").toInstant();
        var after=AnalyticsSchedules.next(day.plusDays(1),"America/Los_Angeles").toInstant();
        assertThat(java.time.Duration.between(before,after).toHours()).isEqualTo(23);
        assertThat(after.atZone(java.time.ZoneId.of("America/Los_Angeles")).getHour()).isEqualTo(10);
    }
    @Test void liveUsesAttributedFiguresAndValidatesTimes() throws Exception {
        var n=(com.fasterxml.jackson.databind.node.ObjectNode)new ObjectMapper().readTree("""
                {"id":"5001","title":"收纳","start_time":"123","end_time":"321",
                 "sales_performance":{"live_attributed_gmv":{"amount":"88.50","currency":"USD"},
                 "live_attributed_sku_orders":5,"live_attributed_items_sold":6,"live_attributed_orders":3},
                 "traffic":{"views":100,"product_impressions":90,"product_clicks":30},
                 "interaction_performance":{"comments":9,"likes":20}}""");
        assertThat(metric(n,Kind.LIVES)).containsEntry("orders",5L).containsEntry("views",100L)
                .containsEntry("likes",20L).containsEntry("comments",9L).doesNotContainKeys("creator","products");
        n.put("end_time","99");
        assertThatThrownBy(()->metric(n,Kind.LIVES)).hasMessageContaining("时间");
        n.put("end_time","987");
        n.remove("traffic");
        assertThatThrownBy(()->metric(n,Kind.LIVES)).hasMessageContaining("product_impressions");
    }
    @Test void numbersMustBePresentAndNoImaginaryClickRate() throws Exception {
        var item=new ObjectMapper().readTree("""
            {"id":"7001","total_performance":{"gmv":{"amount":"27.5","currency":"USD"},"product_impressions":0,
                "product_clicks":0,"sku_orders":0,"items_sold":0,"add_cart_count":0}}""");
        assertThat(metric(item,Kind.PRODUCTS)).doesNotContainKey("ctr");
        var n=(com.fasterxml.jackson.databind.node.ObjectNode)item.get("total_performance");
        n.put("product_impressions",3).put("product_clicks",1);
        assertThat(metric(item,Kind.PRODUCTS).get("ctr").toString()).isEqualTo("33.33");
        n.put("product_clicks",-1);
        assertThatThrownBy(()->metric(item,Kind.PRODUCTS)).hasMessageContaining("product_clicks");
        n.remove("product_clicks");
        assertThatThrownBy(()->metric(item,Kind.PRODUCTS)).hasMessageContaining("product_clicks");
    }
}
