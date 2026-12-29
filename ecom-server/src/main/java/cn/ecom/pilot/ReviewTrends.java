package cn.ecom.pilot;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;

import java.math.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

import static cn.ecom.pilot.Store.*;

/** Merchant exports have platform product IDs. Never infer a SKU or join to observation samples. */
final class ReviewTrends {
    private ReviewTrends() {}
    private static final int PAGE_SIZE=20;
    record Archive(String connection,String remote,String mode,List<String> snapshots) {}

    // Pin only source IDs. A dictionary edit or corrected export produces a new, replayable monthly report.
    static List<Archive> archives(Store s,String shop,PeriodReviews.Dates dates,Instant asOf) {
        var rows=s.db.queryForList("""
            select * from (
                select a.id,a.connection_id,c.remote_id,c.source_mode,a.begins,
                       row_number() over(partition by a.connection_id,a.begins order by a.revision desc) rn
                from shop_analytics a join platform_connection c on c.tenant=a.tenant and c.id=a.connection_id
                where a.tenant=? and c.shop_id=? and a.kind='REVIEWS' and a.begins=a.ends
                  and a.begins between ? and ? and a.checked_at<=?
            ) ranked where rn=1 order by connection_id,begins desc
            """,s.tenant(),shop,dates.priorFrom(),dates.to(),Timestamp.from(asOf));
        var archives=new LinkedHashMap<String,Archive>();
        for (var r:rows) {
            var archive=archives.computeIfAbsent((String)r.get("connection_id"),id->
                    new Archive(id,(String)r.get("remote_id"),(String)r.get("source_mode"),new ArrayList<>()));
            archive.snapshots.add((String)r.get("id"));
        }
        return List.copyOf(archives.values());
    }

    @JsonIgnoreProperties(ignoreUnknown=true)
    private record Month(String zone,PeriodReviews.Dictionary dictionary,List<Archive> ratingArchives) {}
    @JsonIgnoreProperties(ignoreUnknown=true)
    private record Export(String zone,List<Rating> rows) {}
    @JsonIgnoreProperties(ignoreUnknown=true)
    private record Rating(String product,String id,int stars,String original,int record) {}
    record Source(LocalDate day,String snapshot,int revision,int line,String id,int stars,String original,String topic) {}
    record Window(int days,int sample,int low,BigDecimal average,BigDecimal rate) {}
    record Topic(String name,int current,int previous) {}
    record Trend(List<String> products,String product,int duplicates,int excludedDays,Window current,Window previous,
                 BigDecimal change,List<Topic> topics,List<FeedbackClusters.Proposal> suggestions,
                 List<Source> sources,int total,int pageSize) {}

    private static final class Counts {
        int sample,low,sum;
        final Map<String,Integer> topics=new TreeMap<>();
        void add(Source row) {
            sample++;
            sum+=row.stars;
            if (row.stars<=2) {
                low++;
                topics.merge(row.topic,1,Integer::sum);
            }
        }
        BigDecimal divide(int value) {
            return sample==0?null:BigDecimal.valueOf(value).divide(BigDecimal.valueOf(sample),2,RoundingMode.HALF_UP);
        }
        Window window(int days) {return new Window(days,sample,low,divide(sum),divide(low*100));}
    }

    static Trend read(Store s,String shop,LocalDate end,int revision,String connection,String product,String topic,int page) {
        if (page<1 || (!product.isEmpty() && !product.matches("[0-9]{1,40}")) || topic.length()>60)
            throw bad("请检查商品编号、主题和页码");
        var row=s.one("""
            select p.payload from period_review p join platform_connection c on c.tenant=p.tenant and c.shop_id=p.shop_id
            where p.tenant=? and p.shop_id=? and p.cadence='MONTH' and p.end_on=? and p.revision=? and c.id=?
            """,s.tenant(),shop,end,revision,connection);
        var month=s.decode(row.get("payload"),new TypeReference<Month>(){});
        if (month.ratingArchives==null) throw bad("此历史月报未记录商品评价，请按最新资料复盘");
        var archive=month.ratingArchives.stream().filter(a->a.connection.equals(connection)).findFirst()
                .orElseThrow(()->bad("此月报未收录该店铺连接的评价"));
        var args=new ArrayList<Object>(List.of(s.tenant(),connection));
        args.addAll(archive.snapshots);
        String markers=String.join(",",Collections.nCopies(archive.snapshots.size(),"?"));
        var seen=new HashSet<String>();
        var products=new TreeMap<String,List<Source>>();
        var first=end.withDayOfMonth(1);
        // Descending dates make the newest observation authoritative for an ID, including product corrections.
        var days=s.db.query("""
            select id,begins,revision,payload from shop_analytics
            where tenant=? and connection_id=? and kind='REVIEWS' and id in (""" +markers+") order by begins desc",
            (rs,n)->{
                LocalDate date=rs.getDate("begins").toLocalDate();
                var data=s.decode(rs.getString("payload"),new TypeReference<Export>(){});
                if (!month.zone.equals(data.zone)) return null;
                var id=rs.getString("id");
                int version=rs.getInt("revision"),duplicates=0;
                for (var r:data.rows) {
                    if (!seen.add(r.id)) { duplicates++;continue; }
                    String name=month.dictionary.terms().getOrDefault(r.original,r.original);
                    products.computeIfAbsent(r.product,k->new ArrayList<>())
                            .add(new Source(date,id,version,r.record,r.id,r.stars,r.original,name));
                }
                return new Day(date,duplicates);
            },args.toArray());
        if (days.size()!=archive.snapshots.size()) throw conflict("评价原始版本不完整，请核查导入记录");
        int currentDays=0,priorDays=0,duplicates=0,excluded=0;
        for (var day:days) {
            if (day==null) {excluded++;continue;}
            if (day.date.isBefore(first)) priorDays++; else currentDays++;
            duplicates+=day.duplicates;
        }
        String selected=product.isEmpty() && !products.isEmpty()?products.firstKey():product;
        if (!selected.isEmpty() && !products.containsKey(selected)) throw bad("此月报没有该商品的评价");
        var now=new Counts();
        var before=new Counts();
        var matches=new ArrayList<Source>();
        for (var source:products.getOrDefault(selected,List.of())) {
            (source.day.isBefore(first)?before:now).add(source);
            if (topic.isEmpty() || (source.stars<=2 && topic.equals(source.topic))) matches.add(source);
        }
        var names=new TreeSet<>(now.topics.keySet());
        names.addAll(before.topics.keySet());
        var topics=names.stream().map(name->new Topic(name,now.topics.getOrDefault(name,0),before.topics.getOrDefault(name,0)))
                .sorted(Comparator.comparingInt(Topic::current).reversed().thenComparing(Topic::name)).toList();
        Window current=now.window(currentDays),previous=before.window(priorDays);
        BigDecimal change=current.rate==null || previous.rate==null?null:current.rate.subtract(previous.rate);
        if (page>1 && (long)(page-1)*PAGE_SIZE>=matches.size()) throw bad("页码超出范围");
        int offset=(page-1)*PAGE_SIZE;
        return new Trend(List.copyOf(products.keySet()),selected,duplicates,excluded,current,previous,change,topics,
                FeedbackClusters.proposals(names,month.dictionary.terms()),
                matches.subList(offset,Math.min(offset+PAGE_SIZE,matches.size())),matches.size(),PAGE_SIZE);
    }
    private record Day(LocalDate date,int duplicates) {}
}
