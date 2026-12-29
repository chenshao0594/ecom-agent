package cn.ecom.pilot;

import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static cn.ecom.pilot.ShopAnalytics.*;

class ShopSignalsTest {
    private final Bound shop=new Bound("abc","US","America/Los_Angeles","DEMO","owner");
    private final LocalDate day=LocalDate.of(2026,1,1);
    private final PeriodReviews.Dictionary dict=new PeriodReviews.Dictionary(2,Map.of("偏小","尺寸"));
    private static final String ROW="abc,2026-01-01,7001,";
    @Test void groupByExistingShopDictionaryWithoutLosingSources() {
        var report=ShopSignals.parse(Kind.REVIEWS,shop,day,"\uFEFF"+ShopSignals.REVIEWS+"\n"+ROW+"a,1,偏小\n"+ROW+"b,4,尺寸",dict);
        assertThat(report.groups()).hasSize(1);
        var group=report.groups().getFirst();
        assertThat(group.records()).containsExactly(2L,3L);
        assertThat(group.low()).isOne();
        assertThat(group.average()).isEqualByComparingTo("2.50");
        assertThat(report.rows().getFirst()).containsEntry("original","偏小").containsEntry("topic","尺寸");
    }
    @Test void ratiosKeepZeroDenominatorsUnknownAndCheckCohortAndCurrency() {
        String csv=ShopSignals.KEYWORDS+"\n"+ROW+"travel,120,10,2,USD,12.50,100\n"+ROW+"zip,0,0,0,USD,0,0";
        var rows=ShopSignals.parse(Kind.KEYWORDS,shop,day,csv,null).rows();
        assertThat(rows.getFirst()).containsEntry("ctr",new java.math.BigDecimal("8.33"))
                .containsEntry("acos",new java.math.BigDecimal("12.50")).containsEntry("conversion",new java.math.BigDecimal("20.00"));
        assertThat(rows.getLast()).doesNotContainKeys("ctr","conversion","acos");
        for (var invalid:List.of(csv.replace("zip","TRAVEL"),csv.replace("USD","GBP"),csv.replace("120","9"),
                csv.replace("10,2","10,11"),csv.replace("12.50","-2"),csv.replace("USD,0,0","USD,0,1")))
            assertThatThrownBy(()->ShopSignals.parse(Kind.KEYWORDS,shop,day,invalid,null)).hasMessageContaining("400");
    }
    @Test void rejectMixedStoresDuplicateRatingsInvalidDateCsvOrUnexpectedColumns() {
        String csv=ShopSignals.REVIEWS+"\n"+ROW+"a,2,尺寸";
        for (var bad:List.of(csv+"\n"+ROW+"a,3,包装",csv.replace("abc","def"),csv.replace("01-01","01-02"),
                csv.replace("a,2","a,0"),csv+",姓名",csv.replace("尺寸","\"尺寸")))
            assertThatThrownBy(()->ShopSignals.parse(Kind.REVIEWS,shop,day,bad,dict))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }
}
