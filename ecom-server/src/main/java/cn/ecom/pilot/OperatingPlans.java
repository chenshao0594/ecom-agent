package cn.ecom.pilot;

import org.springframework.security.access.prepost.PreAuthorize;

import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;
import java.math.BigDecimal;
import java.security.Principal;
import java.time.LocalDate;
import java.util.*;
import static cn.ecom.pilot.Store.*;

@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}")
class OperatingPlans {
    record Strategy(@Min(1) int revision, @NotBlank @Size(max=500) String positioning,
                    @Size(max=500) String exclusions, @Min(1) @Max(10000000) Integer maxMoq,
                    @DecimalMin("0") @DecimalMax("100") @Digits(integer=3,fraction=2) BigDecimal marginFloor,
                    @Positive @Digits(integer=10,fraction=6) BigDecimal capital, @Pattern(regexp="[A-Z]{3}") String currency) {
        String screen(Map<String,String> quote,Research.Forecast forecast,Research.Investment investment) {
            String identity=String.join(" ",quote.get("name"),quote.get("spec"),quote.get("sku")).toLowerCase(Locale.ROOT);
            for (String word:Objects.toString(exclusions,"").split("[，,、\\n]")) {
                if (!word.isBlank() && identity.contains(word.strip().toLowerCase(Locale.ROOT)))
                    return "命中店铺排除词「"+word.strip()+"」";
            }
            if (maxMoq!=null && investment.quantity()>maxMoq) return "起订量超过店铺上限 "+maxMoq+" 件";
            if (marginFloor!=null && (forecast.marginLow()==null || forecast.marginLow().compareTo(marginFloor)<0))
                return "保守贡献利润率未能达到店铺要求 "+marginFloor+"%";
            if (capital!=null && (!currency.equals(investment.currency()) || investment.totalHigh()==null ||
                    investment.totalHigh().compareTo(capital)>0)) return "首批投入上限无法确认在店铺限额 "+capital+" "+currency+" 内";
            return null;
        }
    }
    record Stage(@Min(1) int revision,
                 @NotNull @Pattern(regexp="SELECT|PREPARE|LAUNCH|TRIAL|GROWTH|MATURE|DECLINE|CLEARANCE") String stage,
                 @NotBlank @Size(max=500) String goal, @NotNull @Size(max=500) String constraints,
                 @NotNull @PositiveOrZero @Digits(integer=12,fraction=6) BigDecimal budget,
                 @NotNull @Pattern(regexp="[A-Z]{3}") String currency, @NotNull LocalDate reviewOn) {}
    static final TypeReference<Strategy> STRATEGY=new TypeReference<>(){};
    private final Store s;
    OperatingPlans(Store s) { this.s=s; }

    static String snapshot(Store s,String shop) {
        var data=s.db.queryForList("select strategy from shop_strategy where tenant=? and shop_id=? order by revision desc limit 1",
                String.class,s.tenant(),shop);
        return data.isEmpty()?null:data.getFirst();
    }
    static List<Map<String,Object>> stages(Store s,String product) {
        return s.db.queryForList("""
            select revision,stage,goal,constraints_note,budget,currency,review_on,actor,created_at
            from product_stage where tenant=? and product_id=? order by revision desc
            """,s.tenant(),product);
    }
    static void writable(Store s,String shop,String actor) {
        s.checkShop(actor,shop);
        if (!Boolean.TRUE.equals(s.one("select enabled from shop where tenant=? and id=?",s.tenant(),shop).get("enabled")))
            throw conflict("店铺已停用");
    }
    @PreAuthorize("@ss.hasAnyPermissions('system:shop:query','ecom:task:create')")
    @GetMapping("/strategy")
    Object strategy(@PathVariable String tenant,@PathVariable String shop,Principal user) {
        return s.feature(tenant,user.getName(),shop,false,"research",()->{
            s.checkShop(user.getName(),shop);
            var rows=s.db.queryForList("select strategy,actor,created_at from shop_strategy where tenant=? and shop_id=? order by revision desc",tenant,shop);
            for (var row:rows) row.put("strategy",s.decode(row.get("strategy"),STRATEGY));
            return rows;
        });
    }
    @PreAuthorize("@ss.hasPermission('system:shop:strategy')")
    @PutMapping("/strategy")
    void strategy(@PathVariable String tenant,@PathVariable String shop,Principal user,@Valid @RequestBody Strategy input) {
        String actor=user.getName();
        s.feature(tenant,actor,shop,true,"research",()->{
            writable(s,shop,actor);

            if ((input.capital==null)!=(input.currency==null)) throw bad("请同时填写资金上限和币种");
            if (input.currency!=null) currency(input.currency);
            String prior=snapshot(s,shop);
            int next=prior==null?1:s.decode(prior,STRATEGY).revision+1;
            if (next!=input.revision) throw conflict("店铺策略已更新，请刷新后重新核对");
            s.db.update("insert into shop_strategy(tenant,shop_id,revision,strategy,actor) values(?,?,?,?,?)",
                    tenant,shop,next,s.encode(input),actor);
            s.record(tenant,actor,shop,"更新店铺选品约束至第 "+next+" 版");
            return null;
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:product:stage')")
    @PutMapping("/products/{product}/stage")
    void stage(@PathVariable String tenant,@PathVariable String shop,@PathVariable String product,Principal user,
               @Valid @RequestBody Stage input) {
        String actor=user.getName();
        s.feature(tenant,actor,shop,true,"research",()->{
            writable(s,shop,actor);
            s.checkProduct(actor,product);
            s.one("select id from product where tenant=? and shop_id=? and id=?",tenant,shop,product);
            currency(input.currency);
            int next=s.db.queryForObject("select coalesce(max(revision),0)+1 from product_stage where tenant=? and product_id=?",
                    Integer.class,tenant,product);
            if (input.revision!=next) throw conflict("商品经营阶段已更新，请刷新后重试");
            s.db.update("""
                insert into product_stage(tenant,product_id,revision,stage,goal,constraints_note,budget,currency,review_on,actor)
                values(?,?,?,?,?,?,?,?,?,?)""",tenant,product,next,input.stage,input.goal.strip(),input.constraints.strip(),
                    input.budget,input.currency,input.reviewOn,actor);
            return null;
        });
    }
    private void currency(String code) {
        try { Currency.getInstance(code); } catch (IllegalArgumentException e) { throw bad("币种无效"); }
    }
}
