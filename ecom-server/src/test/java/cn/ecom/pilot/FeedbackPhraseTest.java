package cn.ecom.pilot;

import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class FeedbackPhraseTest {
    @Test void matchFullSubjectAndDirectionButNeverNegationDifferentPartsOrDuplicateLabels() {
        var phrases=List.of("Travel strap IS too LONG!", "travel strap overly long", "travel strap too short",
                "travel strap is not too long","travel strap not too long","travel strap not overly long",
                "左袖口太紧", "左袖口过于紧了", "左袖口不太紧","左袖口不过紧","左袖口偏松",
                "右袖口偏紧","右袖口偏紧","肩带太短一厘米","肩带过短一厘米");
        var results=FeedbackClusters.proposals(phrases,Map.of());
        assertThat(results).extracting(FeedbackClusters.Proposal::label).containsExactly("travel strap too long","左袖口偏紧");
        assertThat(results.getFirst().reasons()).containsExactlyInAnyOrder("Travel strap IS too LONG!","travel strap overly long");
        assertThat(results.getLast().reasons()).containsExactlyInAnyOrder("左袖口太紧","左袖口过于紧了");
        assertThat(FeedbackClusters.proposals(phrases,Map.of("travel strap too long","reviewed","袖口问题","左袖口过紧")))
                .isEmpty();
    }

    @Test void sameLogicForObservationSamplesAndKnownDictionaryPhrases() {
        var end=LocalDate.of(2025,12,31);
        var reasons=List.of("尺寸过于小了","尺码太小","size is too large","runs large");
        var rows=reasons.stream().map(reason->new PeriodReviews.Feedback("A",reason,1,5,1,null,
                List.of(Map.of("day",end,"issues",1,"sample",5)))).toList();
        var result=FeedbackClusters.suggest(rows,Map.of(),end);
        assertThat(result).extracting(FeedbackClusters.Suggestion::label).containsExactly("尺码偏小","runs large");
        assertThat(result).allSatisfy(r->{
            assertThat(r.current().sample()).isEqualTo(10);
            assertThat(r.change()).isNull();
        });
    }
}
