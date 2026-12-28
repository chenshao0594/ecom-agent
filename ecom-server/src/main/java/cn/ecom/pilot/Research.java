package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.stereotype.Service;
import java.math.*;
import java.time.*;
import java.util.*;

@Service
class Research {
    private final Materials materials;
    private final Store s;
    Research(Materials materials,Store s) { this.materials=materials; this.s=s; }

    record Forecast(String currency, BigDecimal landedLow, BigDecimal landedHigh, BigDecimal profitLow,
                    BigDecimal profitHigh, BigDecimal breakEvenAd, BigDecimal maxAd, List<String> missing, BigDecimal marginLow, BigDecimal marginHigh) {}
    static Forecast forecast(Map<String,String> row,LocalDate asOf) {
        var missing=new ArrayList<String>();
        String currency=row.get("currency");
        BigDecimal price=cost(row,"price","预计售价",missing), purchase=purchase(row,asOf,missing);
        BigDecimal low=cost(row,"freight_low","物流及关税下限",missing), high=cost(row,"freight_high","物流及关税上限",missing);
        BigDecimal fees=cost(row,"fees","平台及支付费用",missing), loss=cost(row,"after_sale","售后损失",missing);
        BigDecimal ad=cost(row,"ad","预计广告费",missing), target=cost(row,"target","目标贡献利润",missing);
        var landedLow=sum(purchase,low); var landedHigh=sum(purchase,high);
        var preAdLow=minus(price,sum(landedHigh,fees,loss)); var preAdHigh=minus(price,sum(landedLow,fees,loss));
        int scale=Math.max(0,Currency.getInstance(currency).getDefaultFractionDigits());
        return new Forecast(currency,round(landedLow,scale),round(landedHigh,scale),round(minus(preAdLow,ad),scale),
                round(minus(preAdHigh,ad),scale),spendLimit(preAdLow,scale),spendLimit(minus(preAdLow,target),scale),missing,
                margin(minus(preAdLow,ad),price),margin(minus(preAdHigh,ad),price));
    }
    private static BigDecimal margin(BigDecimal profit,BigDecimal price) {
        return profit==null || price==null || price.signum()==0?null:profit.movePointRight(2).divide(price,2,RoundingMode.HALF_UP);
    }
    private static BigDecimal purchase(Map<String,String> row,LocalDate asOf,List<String> missing) {
        var purchase=cost(row,"purchase","采购报价",missing);
        if (!row.get("currency").equals(row.get("purchase_currency"))) {
            BigDecimal fx=cost(row,"fx_rate","采购币种兑测算币种的汇率",missing);
            String date=row.getOrDefault("fx_date","");
            if (date.isBlank() || LocalDate.parse(date).isAfter(asOf) || fx==null || fx.signum()<=0) {
                missing.add("有效汇率及生效日期"); purchase=null;
            } else if (purchase!=null) purchase=purchase.multiply(fx);
        }
        return purchase;
    }
    record Investment(String currency,int quantity,BigDecimal purchaseTotal,BigDecimal freightLow,BigDecimal freightHigh,
                      BigDecimal adReserve,BigDecimal totalLow,BigDecimal totalHigh,BigDecimal capitalLimit,
                      String budgetCurrency,String status,List<String> missing) {}
    static Investment investment(Map<String,String> row,LocalDate asOf,Integer quantity,BigDecimal reserve,
                                 BigDecimal limit,String budgetCurrency) {
        int moq=Integer.parseInt(row.get("moq"));
        int units=quantity==null?moq:quantity;
        if (units<moq || units>10_000_000) throw Store.bad("首批数量须达到起订量且最多为一千万件");
        var missing=new ArrayList<String>();
        BigDecimal count=BigDecimal.valueOf(units);
        var goods=multiply(purchase(row,asOf,missing),count);
        var low=multiply(cost(row,"freight_low","物流及关税下限",missing),count);
        var high=multiply(cost(row,"freight_high","物流及关税上限",missing),count);
        if (reserve==null) reserve=multiply(cost(row,"ad","首轮广告预算",missing),count);
        String currency=row.get("currency");
        int scale=Math.max(0,Currency.getInstance(currency).getDefaultFractionDigits());
        var totalLow=round(sum(goods,low,reserve),scale);
        var totalHigh=round(sum(goods,high,reserve),scale);
        String status="未设资金上限";
        if (limit!=null) {
            if (!currency.equals(budgetCurrency)) status="预算币种待换算";
            else if (totalLow!=null && totalLow.compareTo(limit)>0) status="超出预算";
            else if (totalHigh==null || totalLow==null) status="资料待补";
            else status=totalHigh.compareTo(limit)<=0?"预算内":"可能超出预算";
        } else if (!missing.isEmpty()) status="资料待补";
        return new Investment(currency,units,round(goods,scale),round(low,scale),round(high,scale),
                round(reserve,scale),totalLow,totalHigh,limit,budgetCurrency,status,missing);
    }
    private static BigDecimal multiply(BigDecimal value,BigDecimal count) {
        return value==null?null:value.multiply(count);
    }
    private static BigDecimal cost(Map<String,String> row,String key,String label,List<String> missing) {
        var raw=row.getOrDefault(key,"");
        if (raw.isBlank()) { missing.add(label); return null; }
        return new BigDecimal(raw);
    }
    private static BigDecimal sum(BigDecimal... numbers) {
        BigDecimal result=BigDecimal.ZERO;
        for (BigDecimal number:numbers) { if (number==null) return null; result=result.add(number); }
        return result;
    }
    private static BigDecimal minus(BigDecimal left,BigDecimal right) { return left==null || right==null ? null : left.subtract(right); }
    private static BigDecimal round(BigDecimal n,int scale) { return n==null ? null : n.setScale(scale,RoundingMode.HALF_UP); }
    private static BigDecimal spendLimit(BigDecimal n,int scale) {
        // Rounding a spending ceiling up could push contribution below the target.
        return n==null?null:n.setScale(scale,RoundingMode.FLOOR);
    }

    record Citation(String batch,Integer line,String source,String collectedOn,String sample,String demand,String competitor,String complaint) {}
    record Candidate(int line,String sku,String name,String spec,Map<String,String> quote,Forecast forecast,List<Citation> evidence,Investment investment) {}
    record Dossier(List<Candidate> candidates,List<String> gaps,String quoteBatch,String evidenceBatch,String positioning) {}
    Dossier dossier(Map<String,Object> task) {
        String shop=task.get("shop_id").toString(), quote=(String)task.get("quote_id"), evidence=(String)task.get("evidence_id");
        var market=task.get("market").toString();
        var strategy=task.get("strategy_snapshot")==null?null:s.decode(task.get("strategy_snapshot"),OperatingPlans.STRATEGY);
        var limit=(BigDecimal)task.get("capital_limit");
        String budget=(String)task.get("budget_currency");
        if (strategy!=null && strategy.capital()!=null && (limit==null || strategy.currency().equals(budget) && strategy.capital().compareTo(limit)<0)) {
            limit=strategy.capital();
            budget=strategy.currency();
        }
        var today=LocalDate.now(ZoneOffset.UTC);
        var quotes=materials.rows(quote,"QUOTE",shop);
        var evidenceRows=materials.rows(evidence,"EVIDENCE",shop);
        var groups=new LinkedHashMap<List<String>,List<Citation>>();
        for (int i=0;i<evidenceRows.size();i++) addEvidence(groups,evidenceRows.get(i),market,today,evidence,i+2);
        if (task.get("page_evidence")!=null) {
            List<Map<String,String>> page=s.decode(task.get("page_evidence"),new TypeReference<>(){});
            for (var row:page) addEvidence(groups,row,market,today,null,null);
        }
        var gaps=new ArrayList<String>();
        var candidates=new ArrayList<Candidate>();
        for (int i=0;i<quotes.size();i++) {
            var row=quotes.get(i);
            if (!row.get("market").equals(market)) continue;
            var refs=groups.remove(List.of(row.get("sku"),row.get("spec")));
            String name=row.get("name")+"（"+row.get("sku")+"）";
            if (LocalDate.parse(row.get("valid_until")).isBefore(today)) { gaps.add(name+" 的供应商报价已过期"); continue; }
            if (refs==null || refs.isEmpty()) { gaps.add(name+" 缺少同规格且注明样本范围的需求、竞品或差评证据"); continue; }
            var estimate=forecast(row,today);
            var costs=investment(row,today,null,null,limit,budget);
            if (strategy!=null) {
                String reason=strategy.screen(row,estimate,costs);
                if (reason!=null) { gaps.add(name+" · "+reason); continue; }
            }
            candidates.add(new Candidate(i+2,row.get("sku"),row.get("name"),row.get("spec"),row,estimate,refs,costs));
        }
        for (var key:groups.keySet()) gaps.add(key.get(0)+" · "+key.get(1)+" 缺少同规格的供应商报价");
        return new Dossier(candidates,gaps,quote,evidence,strategy==null?null:strategy.positioning());
    }
    // Reports from the first release retain the original quote and its assessment date.
    static void enrichLegacy(Map<String,Object> item,LocalDate asOf,Store s) {
        if (!(item.get("candidate") instanceof Map<?,?> raw) || raw.get("investment")!=null) return;
        Map<String,String> quote=s.json.convertValue(raw.get("quote"),new TypeReference<>(){});
        if (quote==null || !quote.containsKey("moq")) return;
        Map<String,Object> copy=new LinkedHashMap<>(s.json.convertValue(raw,new TypeReference<Map<String,Object>>(){}));
        copy.put("investment",investment(quote,asOf,null,null,null,null));
        if (copy.get("forecast")!=null) {
            Map<String,Object> original=s.json.convertValue(copy.get("forecast"),new TypeReference<>(){});
            var rates=forecast(quote,asOf);
            original.putIfAbsent("marginLow",rates.marginLow());
            original.putIfAbsent("marginHigh",rates.marginHigh());
            copy.put("forecast",original);
        }
        item.put("candidate",copy);
    }
    private void addEvidence(Map<List<String>,List<Citation>> groups,Map<String,String> row,String market,LocalDate today,String batch,Integer line) {
        if (!market.equals(row.get("market")) || LocalDate.parse(row.get("collected_on")).isAfter(today)) return;
        for (String field:List.of("source","demand","complaint","competitor","sample"))
            if (row.getOrDefault(field,"").isBlank()) return;
        var ref=new Citation(batch,line,row.get("source"),row.get("collected_on"),row.get("sample"),
                row.get("demand"),row.get("competitor"),row.get("complaint"));
        groups.computeIfAbsent(List.of(row.get("sku"),row.get("spec")),k -> new ArrayList<>()).add(ref);
    }
}
