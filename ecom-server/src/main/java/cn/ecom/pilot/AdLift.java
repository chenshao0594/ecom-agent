package cn.ecom.pilot;

import java.math.BigDecimal;
import java.math.RoundingMode;
import static cn.ecom.pilot.AdExperiments.Control;

/** 95% Newcombe score interval for the difference between two independent proportions,
 *  scaled to the exposed group. Never infer randomization from free text. */
record AdLift(BigDecimal low,BigDecimal high) {
    private static final double Z=1.959963984540054;

    private record Wilson(double rate,double lower,double upper) {
        static Wilson estimate(int orders,int people) {
            double p=(double)orders/people;
            double z2=Z*Z;
            double centre=(orders+z2/2)/(people+z2);
            double radius=Z*Math.sqrt(orders*(1-p)+z2/4)/(people+z2);
            return new Wilson(p,Math.max(0,centre-radius),Math.min(1,centre+radius));
        }
    }

    static AdLift interval(Control c) {
        if (c==null || !Boolean.TRUE.equals(c.randomized())) return null;
        var a=Wilson.estimate(c.orders(),c.audience());
        var b=Wilson.estimate(c.baselineOrders(),c.baselineAudience());
        double delta=a.rate-b.rate;
        double lower=delta-Math.hypot(a.rate-a.lower,b.upper-b.rate);
        double upper=delta+Math.hypot(a.upper-a.rate,b.rate-b.lower);
        return new AdLift(BigDecimal.valueOf(lower*c.audience()).setScale(4,RoundingMode.FLOOR),
                BigDecimal.valueOf(upper*c.audience()).setScale(4,RoundingMode.CEILING));
    }
}
