package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/** Builds an internal listing from supplier facts. Market observations only inform the brief. */
class Listing {
    record Request(@NotBlank String sourceTask,@Pattern(regexp="en|zh") @NotNull String language,
                   @Size(max=140) String localName,@Size(max=140) String localSpec,
                   @PositiveOrZero int expectedVersion,String previewKey) {}
    record Plan(String currency,BigDecimal price,int stock,BigDecimal adBudget,String period,String stop) {}
    record Pack(String language,String title,String description,List<String> keywords,List<String> points,
                String positioning,List<String> visuals,List<String> video,Plan launch,List<String> checks,
                String sourceTask,String quoteBatch,int line,String testReference,List<String> confirmedFields,List<Research.Citation> evidence) {}
    static Pack generate(Request in,Operations.Basis basis,JsonNode pricing,Map<String,Object> trial,LocalDate date) {
        var c=basis.candidate(); var q=c.quote();
        boolean en=in.language.equals("en");
        var checks=new ArrayList<String>();
        String name=fact(in.localName,q.get("name_"+in.language),c.name(),en);
        String spec=fact(in.localSpec,q.get("spec_"+in.language),c.spec(),en);
        if (name.isEmpty()) checks.add("补充经确认的目标语言品名");
        if (spec.isEmpty()) checks.add("确认目标语言规格及包装件数");
        String material=q.getOrDefault("material_"+in.language,"").strip();
        String dimensions=q.getOrDefault("dimensions_"+in.language,"").strip();
        String use=q.getOrDefault("use_"+in.language,"").strip();
        String audience=q.getOrDefault("audience_"+in.language,"").strip();
        if (material.isEmpty()) checks.add("确认材质");
        if (dimensions.isEmpty()) checks.add("实测尺寸并核对单位");
        if (use.isEmpty() || audience.isEmpty()) checks.add("核实目标人群及使用场景");
        checks.add("核对目标平台类目必填属性、合规资料和素材授权");
        String test=q.getOrDefault("test_result_"+in.language,"").strip();
        String testRef=q.getOrDefault("test_reference","").strip();
        if (test.isEmpty() || testRef.isEmpty()) checks.add("性能或效果承诺待补本款实测记录");

        if (LocalDate.parse(q.get("valid_until")).isBefore(date)) checks.add("报价已过期，更新后复核发布计划");
        String subject=name.isEmpty()?c.sku():name;
        String title=String.join(" – ",List.of(subject,spec).stream().filter(v->!v.isBlank()).toList());
        if (title.length()>180) { title=subject.length()>180?c.sku():subject; checks.add("平台标题长度及规格表达需复核"); }
        var points=new ArrayList<String>();
        if (!spec.isEmpty()) points.add((en?"Configuration: ":"规格：")+spec);
        if (!material.isEmpty()) points.add((en?"Material: ":"材质：")+material);
        if (!dimensions.isEmpty()) points.add((en?"Dimensions: ":"尺寸：")+dimensions);
        if (!test.isEmpty() && !testRef.isEmpty()) points.add((en?"Sample test: ":"样品实测：")+test);
        if (!use.isEmpty()) points.add((en?"Intended use: ":"使用场景：")+use);
        String description=subject+(en?". ":"。")+String.join(en?". ":"。",points);
        var keywords=new LinkedHashSet<String>();
        for (String term:List.of(name,spec,use,material)) if (!term.isBlank()) keywords.add(term.toLowerCase(Locale.ROOT));
        String positioning=(audience.isBlank()?"目标用户待验证":audience)+" · "+(use.isBlank()?"使用场景待验证":use);
        if ((audience.isBlank() || use.isBlank()) && !c.evidence().isEmpty())
            positioning+="。待验证的市场需求："+c.evidence().getFirst().demand();
        String measured=dimensions.isEmpty()?(en?"measure the actual sample first":"先实测样品"):dimensions;
        String contents=spec.isEmpty()?subject:subject+" ("+spec+")";
        List<String> visuals=en?List.of("Main image: photograph "+contents+" and all supplied items on a clear background.",
                "Size comparison: photograph "+subject+" beside a ruler. Measurement guide: "+measured+"."):
                List.of("主图：拍摄"+contents+"及实际随附物品。","尺寸对比：将实物与量尺同框。尺寸标注："+measured+"。");
        List<String> video=en?List.of("0–3s: introduce "+subject+".","3–8s: show "+(use.isBlank()?"the actual sample":use)+" in one continuous shot.",
                "8–12s: show the contents and measured dimensions close up."):List.of("0–3 秒：展示"+subject+"。","3–8 秒：连续实拍"+(use.isBlank()?"样品外观":use)+"。","8–12 秒：展示随附物品和实测尺寸。");
        var inputs=pricing.path("inputs");
        BigDecimal price=amount(inputs,"price",q.get("price"));
        var launchQuote=new LinkedHashMap<>(q);
        if (inputs.hasNonNull("ad")) launchQuote.put("ad",inputs.get("ad").asText());
        var inv=Research.investment(launchQuote,date,inputs.hasNonNull("quantity")?inputs.get("quantity").intValue():null,
                amount(inputs,"adReserve",null),null,null);
        BigDecimal ad=inv.adReserve();
        String period="建议试卖 14 天，起止日期待确认";
        String stop="触及广告预算或每件贡献利润低于目标时暂停扩量并复核";
        if (!trial.isEmpty()) {
            period=trial.get("start_on")+" ～ "+trial.get("due_on");
            ad=(BigDecimal)trial.get("ad_budget");
            stop+="；每件目标 "+trial.get("target_profit")+" "+q.get("currency")+"。复查："+trial.get("criteria");
        } else {
            var target=amount(inputs,"target",q.get("target"));
            if (target!=null) stop+="（每件目标 "+target.toPlainString()+" "+q.get("currency")+"）";
        }
        if (ad==null || price==null) checks.add("补齐售价和广告测试预算");
        var confirmed=new ArrayList<String>();
        if (in.localName!=null && !in.localName.isBlank()) confirmed.add("本地品名");
        if (in.localSpec!=null && !in.localSpec.isBlank()) confirmed.add("本地规格");
        return new Pack(in.language,title,description,new ArrayList<>(keywords),points,positioning,visuals,video,
                new Plan(q.get("currency"),price,inv.quantity(),ad,period,stop),checks,in.sourceTask,basis.quoteBatch(),c.line(),!test.isEmpty()?testRef:"",confirmed,c.evidence());
    }
    private static String fact(String confirmed,String translated,String raw,boolean en) {
        if (confirmed!=null && !confirmed.isBlank()) return confirmed.strip();
        if (translated!=null && !translated.isBlank()) return translated.strip();
        if (raw!=null && (!en || raw.matches("[\\p{IsLatin}\\p{N}\\p{P}\\p{Zs}×]+"))) return raw.strip();
        return "";
    }
    private static BigDecimal amount(JsonNode inputs,String key,String fallback) {
        return inputs.hasNonNull(key)?inputs.get(key).decimalValue():fallback==null || fallback.isBlank()?null:new BigDecimal(fallback);
    }
}
