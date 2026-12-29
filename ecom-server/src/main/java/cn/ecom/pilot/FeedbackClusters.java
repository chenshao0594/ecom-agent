package cn.ecom.pilot;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/** Candidate labels only. Never merge counts until the shop explicitly accepts a mapping. */
final class FeedbackClusters {
    private FeedbackClusters() {}

    record Window(long issues,long sample,BigDecimal rate) {}
    record Suggestion(String sku,String label,List<String> reasons,Window previous,Window current,BigDecimal change) {}
    private record Key(String sku,String label) {}

    record Proposal(String label,List<String> reasons) {}
    // Match an entire short phrase. Keep the subject and the direction, including e.g. tight vs loose.
    private static final Pattern ZH=Pattern.compile("([\\p{IsHan}]{1,12}?)(?:偏|太|过于|过)([短长宽窄轻重大小松紧厚薄软硬])了?");
    private static final Pattern EN=Pattern.compile(
            "([a-z]{2,}(?: [a-z]{2,}){0,3}?)(?: is| are)? (?:too|overly) (short|long|heavy|light|tight|loose|small|large|wide|narrow|thin|thick|soft|hard)");
    private static final Pattern EXCLUDE=Pattern.compile("[不没无未非否别或但却且与和]|\\b(?:not|no|never|is|are|neither|without|nor|but|or|and)\\b");

    private static String descriptive(String phrase) {
        var zh=ZH.matcher(phrase);
        if (zh.matches() && !EXCLUDE.matcher(zh.group(1)).find()) return zh.group(1)+"偏"+zh.group(2);
        var en=EN.matcher(phrase);
        if (en.matches() && !EXCLUDE.matcher(en.group(1)).find()) return en.group(1)+" too "+en.group(2);
        return null;
    }

    private static String label(String text) {
        if (text.length()>60 || text.contains("=") || text.chars().anyMatch(Character::isISOControl)) return null;
        String phrase=Normalizer.normalize(text,Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT)
                .replaceAll("\\s+"," ").replaceFirst("[.!。！]+$","");
        String normalized=descriptive(phrase);
        if (normalized!=null) phrase=normalized;
        return switch (phrase) {
            case "拉链卡住","拉链卡顿","拉链卡","拉链不顺","拉链不顺畅" -> "拉链卡顿";
            case "尺码偏小","尺寸偏小","尺码太小","尺寸太小","尺码过小" -> "尺码偏小";
            case "尺码偏大","尺寸偏大","尺码太大","尺寸太大","尺码过大" -> "尺码偏大";
            case "包装破损","外包装破损","包装破了","外包装破了" -> "包装破损";
            case "runs small","size too small","fits too small" -> "runs small";
            case "runs large","size too large","fits too large" -> "runs large";
            case "zipper sticks","zipper gets stuck","stuck zipper" -> "zipper sticks";
            case "packaging damaged","damaged packaging" -> "damaged packaging";
            default -> normalized;
        };
    }

    private static Set<String> reserved(Map<String,String> terms) {
        var result=new HashSet<>(terms.keySet());
        result.addAll(terms.values());
        for (String term:List.copyOf(result)) {
            String family=label(term);
            if (family!=null) result.add(family);
        }
        return result;
    }

    // Ratings have one shared denominator per product. Group names only, never add samples per name.
    static List<Proposal> proposals(Collection<String> topics,Map<String,String> terms) {
        var reserved=reserved(terms);
        var groups=new TreeMap<String,SortedSet<String>>();
        for (var topic:topics) {
            String label=label(topic);
            if (label==null || reserved.contains(label) || reserved.contains(topic)) continue;
            groups.computeIfAbsent(label,k->new TreeSet<>()).add(topic);
        }
        return groups.entrySet().stream().filter(e->e.getValue().size()>1)
                .map(e->new Proposal(e.getKey(),List.copyOf(e.getValue()))).toList();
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
        var reserved=reserved(terms);
        var grouped=new LinkedHashMap<Key,List<PeriodReviews.Feedback>>();
        for (var row:rows) {
            String label=label(row.reason());
            if (label==null || reserved.contains(label) || reserved.contains(row.reason())) continue;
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
