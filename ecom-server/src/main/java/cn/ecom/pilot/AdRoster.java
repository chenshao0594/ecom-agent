package cn.ecom.pilot;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.apache.commons.csv.CSVFormat;

import static cn.ecom.pilot.Store.bad;

/** A source roster also contains non-buyers. Never persist their participant IDs. */
record AdRoster(AdContribution.Assignment buyers,String digest) {
    static final String HEADER="experiment_id,participant_key,group,order_id";
    static AdRoster parse(String experiment,AdExperiments.Control control,AdContribution.Assignment input) {
        if (control==null || !Boolean.TRUE.equals(control.randomized())) throw bad("请先确认同期独立随机分组");
        if (!input.exposed().isEmpty() || !input.holdout().isEmpty()) throw bad("分组表与手填名单只能选一种");
        String text=input.roster();
        if (text.getBytes(StandardCharsets.UTF_8).length>500000) throw bad("分组表不能超过 500 KB");
        var people=new TreeMap<String,String>();
        var exposed=new ArrayList<String>();
        var holdout=new ArrayList<String>();
        int total=0;
        if (text.startsWith("\uFEFF")) text=text.substring(1);
        try (var csv=CSVFormat.RFC4180.parse(new StringReader(text))) {
            var rows=csv.iterator();
            if (!rows.hasNext() || !rows.next().toList().equals(List.of(HEADER.split(","))))
                throw bad("请使用四列分组表 "+HEADER);
            while (rows.hasNext()) {
                var r=rows.next();
                if (r.size()!=4 || !r.get(0).equals(experiment)) throw bad("分组表列数或实验编号不符");
                String key=r.get(1),group=r.get(2),order=r.get(3);
                if (!key.matches("[A-Za-z0-9_-]{1,80}") || people.put(key,group+":"+order)!=null)
                    throw bad("匿名成员编号格式异常或跨行重复");
                if (!group.equals("EXPOSED") && !group.equals("HOLDOUT")) throw bad("组别只能是 EXPOSED 或 HOLDOUT");
                if (group.equals("EXPOSED")) total++;
                if (order.length()>160 || !order.equals(order.strip()) || order.chars().anyMatch(Character::isISOControl))
                    throw bad("分组表内的订单号格式不正确");
                if (!order.isEmpty()) (group.equals("EXPOSED")?exposed:holdout).add(order);
            }
        } catch (IOException | UncheckedIOException e) { throw bad("分组表 CSV 格式异常"); }
        if (total!=control.audience() || people.size()-total!=control.baselineAudience())
            throw bad("两组人数与登记不符，请保留未下单成员");
        var canonical=new StringBuilder(experiment);
        people.forEach((key,value)->canonical.append('\n').append(key).append(':').append(value));
        return new AdRoster(new AdContribution.Assignment(exposed,holdout,input.certified()),TikTokShop.digest(canonical.toString()));
    }
}
