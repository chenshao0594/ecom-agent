package cn.ecom.pilot;

import org.apache.commons.csv.*;
import java.io.*;
import java.math.*;
import java.time.LocalDate;
import java.util.*;
import static cn.ecom.pilot.ShopAnalytics.*;
import static cn.ecom.pilot.Store.*;

/** Merchant-authorized daily exports. Retain row evidence without buyer names or review text. */
final class ShopSignals {
    static final String REVIEWS="shop_id,date,product_id,review_id,stars,topic";
    static final String KEYWORDS="shop_id,date,product_id,keyword,impressions,clicks,orders,currency,spend,gmv";
    record Report(String zone,LocalDate day,String fingerprint,int dictionary,List<Map<String,Object>> rows,
                  List<Group> groups) {}
    record Group(String topic,int count,int low,BigDecimal average,List<Long> records) {}

    static Report parse(Kind kind,Bound bound,LocalDate day,String csv,PeriodReviews.Dictionary dictionary) {
        boolean reviews=kind==Kind.REVIEWS;
        var header=List.of((reviews?REVIEWS:KEYWORDS).split(","));
        var rows=new ArrayList<Map<String,Object>>();
        var seen=new HashSet<String>();
        String text=csv.startsWith("\uFEFF")?csv.substring(1):csv;
        try (var parser=CSVFormat.RFC4180.builder().setTrim(true).build().parse(new StringReader(text))) {
            for (var row:parser) {
                if (row.getRecordNumber()==1) {
                    if (!row.toList().equals(header)) throw bad("请按下载的模板填写列名和顺序");
                    continue;
                }
                if (rows.size()>=1000) throw bad("每天最多 1000 条记录");
                if (row.size()!=header.size() || !row.get(0).equals(bound.remote()) || !row.get(1).equals(day.toString()))
                    throw bad("第 "+row.getRecordNumber()+" 条的店铺、日期或列数不符");
                String product=row.get(2);
                if (!product.matches("[0-9]{1,40}")) throw bad("商品 ID 须为平台编号");
                var data=new TreeMap<String,Object>();
                data.put("record",row.getRecordNumber());data.put("product",product);
                if (reviews) review(row,data,seen,dictionary);
                else keyword(row,data,seen,bound.market());
                rows.add(data);
            }
        } catch (IOException | UncheckedIOException ex) { throw bad("CSV 格式不正确，请检查引号和换行"); }
        if (rows.isEmpty()) throw bad("请导入至少一行有效数据");
        return new Report(bound.zone(),day,TikTokShop.digest(text),reviews?dictionary.revision():0,rows,reviews?groups(rows):List.of());
    }
    private static String label(String raw) {
        if (raw.isBlank() || raw.length()>60 || raw.chars().anyMatch(Character::isISOControl))
            throw bad("主题或关键词需为 1 至 60 字的单行文本");
        return raw.strip().replaceAll("\\s+"," ");
    }
    private static void review(CSVRecord r,Map<String,Object> data,Set<String> seen,PeriodReviews.Dictionary dictionary) {
        String id=r.get(3),topic=label(r.get(5));
        if (!id.matches("[a-zA-Z0-9_-]{1,64}") || !seen.add(id) || !r.get(4).matches("[1-5]"))
            throw bad("第 "+r.getRecordNumber()+" 条的评价编号重复、格式错误或星级超出 1 至 5");
        data.put("id",id);data.put("stars",Integer.parseInt(r.get(4)));
        data.put("original",topic);data.put("topic",dictionary.terms().getOrDefault(topic,topic));
    }
    private static int count(String value) {
        if (!value.matches("[0-9]{1,9}")) throw bad("曝光、点击和成交人数须为非负整数，最多 9 位");
        return Integer.parseInt(value);
    }
    private static BigDecimal amount(String value) {
        if (!value.matches("[0-9]{1,10}(\\.[0-9]{1,4})?")) throw bad("金额须为非负数，最多 4 位小数");
        return new BigDecimal(value);
    }
    private static void percent(Map<String,Object> data,String name,BigDecimal a,BigDecimal b) {
        if (b.signum()!=0) data.put(name,a.movePointRight(2).divide(b,2,RoundingMode.HALF_UP));
    }
    private static void keyword(CSVRecord r,Map<String,Object> data,Set<String> seen,String market) {
        String term=label(r.get(3)),currency=r.get(7);
        if (!seen.add(r.get(2)+"|"+term.toLowerCase(Locale.ROOT))) throw bad("同一商品的关键词重复，请按日汇总后导入");
        int views=count(r.get(4)),clicks=count(r.get(5)),orders=count(r.get(6));
        if (orders>clicks || clicks>views) throw bad("同一批用户的成交人数不能超过点击人数，点击人数不能超过曝光人数");
        if (currency.isBlank() || !currency.equals(ListingRules.draftCurrency(market))) throw bad("需要店铺当地结算币种");
        var spend=amount(r.get(8));
        var sales=amount(r.get(9));
        if (orders==0 && sales.signum()!=0) throw bad("成交人数为零时请核对成交额");
        data.put("keyword",term);data.put("impressions",views);data.put("clicks",clicks);data.put("orders",orders);
        data.put("currency",currency);data.put("spend",spend);data.put("gmv",sales);
        percent(data,"ctr",BigDecimal.valueOf(clicks),BigDecimal.valueOf(views));
        percent(data,"conversion",BigDecimal.valueOf(orders),BigDecimal.valueOf(clicks));
        percent(data,"acos",spend,sales);
        data.put("advice",spend.signum()>0 && sales.signum()==0?"有花费无成交额，核查搜索意图和归因窗口":
                views==0?"暂无曝光，核查商品可见性":clicks==0?"有曝光无点击，复查主图和标题":
                orders==0?"有点击无成交，复查售价和配送承诺":"结合毛利和退款复查投入");
    }
    private static List<Group> groups(List<Map<String,Object>> rows) {
        var byTopic=new TreeMap<String,List<Map<String,Object>>>();
        for (var r:rows) byTopic.computeIfAbsent((String)r.get("topic"),k->new ArrayList<>()).add(r);
        var result=new ArrayList<Group>();
        byTopic.forEach((topic,list)->{
            int sum=0,low=0;
            var records=new ArrayList<Long>();
            for (var r:list) {
                int stars=(int)r.get("stars");
                sum+=stars;
                if (stars<=2) low++;
                records.add((long)r.get("record"));
            }
            result.add(new Group(topic,list.size(),low,BigDecimal.valueOf(sum).divide(BigDecimal.valueOf(list.size()),2,RoundingMode.HALF_UP),records));
        });
        result.sort(Comparator.comparingInt(Group::low).reversed().thenComparing(Group::average));
        return result;
    }
}
