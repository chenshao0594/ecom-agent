package cn.ecom.pilot;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import static cn.ecom.pilot.AdExperiments.*;
import static org.assertj.core.api.Assertions.*;

class AdLiftTest {
    private final LocalDate day=LocalDate.of(2026,1,8);

    private Map<String,Object> assess(Control control,String spend) {
        var t=new Trial(UUID.randomUUID(),"p","1","短视频","7 天",day,day,"USD",new BigDecimal(spend),12,
                control,null,null);
        var quote=new HashMap<>(Map.of("currency","USD","purchase_currency","USD","price","30","purchase","8",
                "freight_low","6","freight_high","6","fees","5","after_sale","2","target","3","ad","5"));
        quote.put("valid_until","2099-12-31");
        return calculate(t,quote,Map.of("available_units","400","avg_daily_units","20","replenishment_days","2"),
                Map.of("stage","TRIAL","budget",new BigDecimal("1000"),"currency","USD","review_on",day.plusDays(5)),day.plusDays(1));
    }

    @Test void noImplicitRandomizationAndNoRecommendationFromUncertainDifference() {
        var observed=assess(new Control(1000,200,1000,30,"随机留出"),"10");
        assertThat(observed).doesNotContainKey("liftInterval").containsEntry("advice","暂缓扩大预算");
        var small=assess(new Control(10,2,10,1,"留出",true),"1");
        var interval=(AdLift)small.get("liftInterval");
        assertThat(interval.low()).isNegative();
        assertThat(interval.high()).isGreaterThan(BigDecimal.ONE);
        assertThat(small).containsEntry("advice","暂缓扩大预算");
        assertThat(assess(new Control(8,8,8,0,"留出",true),"1")).containsEntry("advice","暂缓扩大预算");
    }

    @Test void onlyAConservativeLiftThatMeetsTargetCanSuggestAnIncrease() {
        var c=new Control(1000,100,500,10,"留出",true);
        var strong=assess(c,"60");
        var bounds=(AdLift)strong.get("liftInterval");
        assertThat(bounds.low()).isBetween(BigDecimal.valueOf(50),BigDecimal.valueOf(65));
        assertThat(bounds.high()).isBetween(BigDecimal.valueOf(95),BigDecimal.valueOf(110));
        assertThat(strong).containsEntry("advice","可申请小步放量，复查增量与库存");
        assertThat(assess(c,"450")).containsEntry("advice","暂缓扩大预算");
    }

    @Test void nonpositiveLiftStillShowsSpendAndContributionWithoutDividingByLift() {
        var loss=assess(new Control(1000,2,500,2,"留出",true),"60");
        assertThat((BigDecimal)loss.get("incrementalContribution")).isEqualByComparingTo("-78");
        assertThat(loss).doesNotContainKeys("incrementalCost","unitContribution");
        var zero=assess(new Control(1000,0,500,0,"留出",true),"60");
        assertThat((BigDecimal)zero.get("incrementalContribution")).isEqualByComparingTo("-60");
        assertThat(((AdLift)zero.get("liftInterval")).low()).isNegative();
    }
}
