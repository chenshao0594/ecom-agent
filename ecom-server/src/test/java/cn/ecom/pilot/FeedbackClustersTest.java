package cn.ecom.pilot;

import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FeedbackClustersTest {
    private static final LocalDate END=LocalDate.of(2026,11,30);
    private PeriodReviews.Feedback row(String sku,String phrase,int days,int count) {
        return new PeriodReviews.Feedback(sku,phrase,count,20,1,null,
                List.of(Map.of("issues",count,"sample",20,"day",END.minusDays(days))));
    }
    @Test void splitAtFortyFiveDaysAndRespectManualDecisions() {
        var rows=List.of(row("A","尺码偏小",45,4),row("A","尺寸偏小",44,2),row("A","尺码不偏小",43,8),
                row("A","尺码偏大",0,5),row("B","尺寸太小",30,9));
        var result=FeedbackClusters.suggest(rows,Map.of(),END);
        assertEquals(1,result.size());
        assertEquals(2,result.getFirst().reasons().size());
        assertEquals(-10,result.getFirst().change().intValueExact());
        assertTrue(FeedbackClusters.suggest(rows,Map.of("尺码偏小","尺寸问题"),END).isEmpty());
        assertTrue(FeedbackClusters.suggest(rows,Map.of("偏紧","尺寸偏小"),END).isEmpty());
    }
    @Test void keepMissingPeriodUnknown() {
        var rows=List.of(row("B","Runs Small!",0,3),row("B","size too small",1,5),row("B","not too small",2,9));
        var entry=FeedbackClusters.suggest(rows,Map.of(),END).getFirst();
        assertEquals("runs small",entry.label());
        assertNull(entry.previous().rate());
        assertNull(entry.change());
        assertEquals(40,entry.current().sample());
    }
}
