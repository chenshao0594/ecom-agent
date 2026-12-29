package cn.ecom.pilot;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.*;

/** Suggestions only. Exact phrases keep opposite and negated complaints separate. */
final class FeedbackClusters {
    private FeedbackClusters() {}

    record Window(long issues,long sample,BigDecimal rate) {}
    record Suggestion(String sku,String label,List<String> reasons,Window previous,Window current,BigDecimal change) {}
    private record Key(String sku,String label) {}

    private static String label(String text) {
        String phrase=Normalizer.normalize(text,Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT)
                .replaceAll("\\s+"," ").replaceFirst("[.!。！]+$","");
        return switch (phrase) {
            case "拉链卡住","拉链卡顿","拉链卡","拉链不顺","拉链不顺畅" -> "拉链卡顿";
            case "尺码偏小","尺寸偏小","尺码太小","尺寸太小","尺码过小" -> "尺码偏小";
            case "尺码偏大","尺寸偏大","尺码太大","尺寸太大","尺码过大" -> "尺码偏大";
            case "包装破损","外包装破损","包装破了","外包装破了" -> "包装破损";
            case "runs small","size too small","fits too small" -> "runs small";
            case "runs large","size too large","fits too large" -> "runs large";
            case "zipper sticks","zipper gets stuck","stuck zipper" -> "zipper sticks";
            case "packaging damaged","damaged packaging" -> "damaged packaging";
            default -> null;
        };
    }

    private static class Counts {
        long issues,sample;
        void add(Map<String,Object> source) {
            issues+=((Number)source.get("issues")).longValue();
            sample+=((Number)source.get("sample")).longValue();
        }
        Window window() {
            return new Window(issues,sample,sample==0?null:BigDecimal.valueOf(issues).movePointRight(2)
                    .divide(BigDecimal.valueOf(sample),2,RoundingMode.HALF_UP));
        }
    }

    static List<Suggestion> suggest(List<PeriodReviews.Feedback> rows,Map<String,String> terms,LocalDate end) {
        var grouped=new LinkedHashMap<Key,List<PeriodReviews.Feedback>>();
        for (var row:rows) {
            String label=label(row.reason());
            if (label==null || terms.containsKey(label) || terms.containsValue(row.reason())) continue;
            grouped.computeIfAbsent(new Key(row.sku(),label),key->new ArrayList<>()).add(row);
        }
        var result=new ArrayList<Suggestion>();
        grouped.forEach((key,matches)->{
            if (matches.size()<2) return;
            var before=new Counts();
            var after=new Counts();
            for (var match:matches) for (var source:match.sources()) {
                var date=LocalDate.parse(source.get("day").toString());
                (date.isBefore(end.minusDays(44))?before:after).add(source);
            }
            var previous=before.window();
            var current=after.window();
            result.add(new Suggestion(key.sku,key.label,matches.stream().map(PeriodReviews.Feedback::reason).sorted().toList(),
                    previous,current,current.rate==null || previous.rate==null?null:current.rate.subtract(previous.rate)));
        });
        return result;
    }
}
