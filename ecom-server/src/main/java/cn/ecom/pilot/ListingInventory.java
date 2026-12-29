package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

import static cn.ecom.pilot.Store.*;

/** A merchant declares physical pools. Equal warehouse labels in two shops prove nothing. */
@RestController
@RequestMapping("/api/w/{tenant}/products/{product}/sites")
class ListingInventory {
    private final Store s;
    ListingInventory(Store s) { this.s=s; }
    private static final String CODE="[A-Za-z0-9_-]{1,64}";
    private static final TypeReference<Map<String,String>> POOLS=new TypeReference<>(){};
    private static final TypeReference<Map<String,Long>> UNITS=new TypeReference<>(){};
    private Map<String,Long> units(Object raw) {
        return raw==null?new TreeMap<>():new TreeMap<>(s.decode(raw,UNITS));
    }
    record Link(@Min(0) int revision,@Pattern(regexp=CODE) String groupCode,
                @Size(max=64) String connectionId,@Size(max=80) String skuId,
                @NotNull @Size(max=200) Map<@NotBlank String,@NotNull @Pattern(regexp=CODE) String> pools) {}
    private Map<String,Object> product(String actor,String id) {
        s.require(s.tenant(),actor,"diagnosis");
        s.checkProduct(actor,id);
        var p=s.one("""
                select p.shop_id,p.sku,l.revision,l.allocation,l.group_code,l.connection_id,l.sku_id,l.pools
                from product p left join listing_inventory l on l.tenant=p.tenant and l.product_id=p.id
                where p.tenant=? and p.id=?
                """,s.tenant(),id);
        s.checkShop(actor,(String)p.get("shop_id"));
        if (p.get("pools")!=null) p.put("pools",s.decode(p.get("pools"),POOLS));
        return p;
    }
    private List<Map<String,Object>> balances(String shop,String sku) {
        return s.db.queryForList("""
            select c.id connection_id,c.remote_id,c.source_mode,w.product_id,w.sku_id,w.warehouse_id,w.available_qty,
                   w.request_id,w.observed_at,w.run_id,w.seller_sku
            from platform_connection c join platform_sync r on r.tenant=c.tenant and r.connection_id=c.id
            join platform_stock w on w.tenant=r.tenant and w.run_id=r.id
            where c.tenant=? and c.shop_id=? and c.enabled and w.seller_sku=? and r.state='SUCCEEDED'
            and r.seq=(select max(x.seq) from platform_sync x where x.tenant=c.tenant and x.connection_id=c.id and x.state='SUCCEEDED')
            order by c.id,w.sku_id,w.warehouse_id
            """,s.tenant(),shop,sku).stream().filter(r->sku.equals(r.get("seller_sku"))).toList();
    }
    @PutMapping
    @PreAuthorize("@ss.hasPermission('ecom:product:sites') and @ss.hasPermission('ecom:product:query') and @ss.hasPermission('ecom:sync:query')")
    Object save(@PathVariable String tenant,@PathVariable String product,Principal user,@Valid @RequestBody Link link) {
        String actor=user.getName();
        return s.feature(tenant,actor,product,true,"research",()->{
            s.lockWorkspace(tenant);
            var p=product(actor,product);
            String shop=(String)p.get("shop_id");
            if (!Boolean.TRUE.equals(s.one("select enabled from shop where tenant=? and id=?",tenant,shop).get("enabled")))
                throw conflict("店铺已停用");
            int revision=p.get("revision")==null?0:(int)p.get("revision");
            if (revision!=link.revision) throw conflict("同款关联已变化，请刷新重试");
            if (!units(p.get("allocation")).isEmpty()) throw conflict("请先释放本站预留的库存");
            if (link.groupCode==null) {
                if (revision==0 || link.connectionId!=null || link.skuId!=null || !link.pools.isEmpty()) throw bad("解除关联参数无效");
            } else {
                var keys=new HashSet<String>();
                for (var row:balances(shop,(String)p.get("sku"))) {
                    if (row.get("connection_id").equals(link.connectionId) && row.get("sku_id").equals(link.skuId))
                        keys.add((String)row.get("warehouse_id"));
                }
                if (keys.isEmpty() || !keys.equals(link.pools.keySet())) throw bad("请使用本店最近成功同步的 SKU 并标明每个仓库的实物库存池");
            }
            String code=link.groupCode==null?null:link.groupCode.toUpperCase(Locale.ROOT);
            var pools=new TreeMap<String,String>();
            link.pools.forEach((k,v)->pools.put(k,v.toUpperCase(Locale.ROOT)));
            try {
                if (revision==0) s.db.update("""
                    insert into listing_inventory(tenant,product_id,group_code,connection_id,sku_id,pools,revision,actor,updated_at)
                    values(?,?,?,?,?,?,1,?,current_timestamp(6))
                    """,tenant,product,code,link.connectionId,link.skuId,s.encode(pools),actor);
                else s.db.update("""
                    update listing_inventory set group_code=?,connection_id=?,sku_id=?,pools=?,revision=revision+1,actor=?,updated_at=current_timestamp(6)
                    where tenant=? and product_id=?
                    """,code,link.connectionId,link.skuId,s.encode(pools),actor,tenant,product);
            } catch (DuplicateKeyException duplicate) { throw conflict("平台 SKU 已关联其他商品"); }
            s.record(tenant,actor,product,"同款库存关联 v"+(revision+1)+" · "+Objects.toString(code,"解除关联"));
            return Map.of("revision",revision+1);
        });
    }
    static class Inventory {
        final Map<String,Long> pools=new TreeMap<>();
        final Set<String> issues=new LinkedHashSet<>();
        String mode;
        void include(String pool,long quantity,String source,Instant observed,Instant now) {
            if (mode!=null && !mode.equals(source)) issues.add("合成演示与正式店铺不能混算");
            mode=source;
            if (observed.isBefore(now.minus(Duration.ofDays(1))) || observed.isAfter(now.plusSeconds(60)))
                issues.add("库存快照已过期或时间异常，请重新同步");
            var old=pools.putIfAbsent(pool,quantity);
            if (old!=null && old!=quantity) issues.add("库存池 "+pool+" 的可售量不一致");
        }
        final Map<String,Long> allocated=new TreeMap<>();
        void accumulate(Map<String,Long> entries) {
            entries.forEach((k,n)->allocated.merge(k,n,Math::addExact));
        }
        long free(String pool) {
            return pools.getOrDefault(pool,0L)-allocated.getOrDefault(pool,0L);
        }
        Long total() {
            return pools.isEmpty() || !issues.isEmpty()?null:pools.values().stream().reduce(0L,Math::addExact);
        }
    }
    record Allocation(@Min(1) int revision,@NotNull @Pattern(regexp=CODE) String pool,
                      @NotNull @Min(0) @Max(1000000000) Long units) {}
    @PutMapping("/allocation")
    @PreAuthorize("@ss.hasPermission('ecom:product:allocate') and @ss.hasPermission('ecom:product:query') and @ss.hasPermission('ecom:sync:query')")
    Object allocate(@PathVariable String tenant,@PathVariable String product,Principal user,@Valid @RequestBody Allocation input) {
        String actor=user.getName();
        return s.feature(tenant,actor,product,true,"research",()->{
            var p=product(actor,product);
            if (!Objects.equals(p.get("revision"),input.revision) || p.get("group_code")==null)
                throw conflict("关联已变化，请刷新后再分配");
            if (!((Map<?,?>)p.get("pools")).containsValue(input.pool)) throw bad("本站未关联此库存池");
            var current=units(p.get("allocation"));
            long prior=current.getOrDefault(input.pool,0L);
            if (input.units>prior) {
                var inventory=new Inventory();
                var group=sites(tenant,actor,product,p,inventory);
                if (!Boolean.TRUE.equals(group.get("complete")) || inventory.total()==null) throw conflict("请核对所有关联店铺的权限及库存快照");
                if (input.units-prior>inventory.free(input.pool)) throw conflict("超出库存池剩余可分配数量");
            }
            if (input.units==0) current.remove(input.pool);
            else current.put(input.pool,input.units);
            s.db.update("""
                update listing_inventory set allocation=?,revision=revision+1,actor=?,updated_at=current_timestamp(6)
                where tenant=? and product_id=?""",s.encode(current),actor,tenant,product);
            s.record(tenant,actor,product,"库存池 "+input.pool+" 本站预留 "+prior+" → "+input.units);
            return Map.of("revision",input.revision+1);
        });
    }
    @GetMapping
    @PreAuthorize("@ss.hasPermission('ecom:product:query') and @ss.hasPermission('ecom:sync:query')")
    Object read(@PathVariable String tenant,@PathVariable String product,Principal user) {
        String actor=user.getName();
        return s.feature(tenant,actor,product,false,"research",()->sites(tenant,actor,product,product(actor,product),new Inventory()));
    }
    private Map<String,Object> sites(String tenant,String actor,String product,Map<String,Object> p,Inventory summary) {
        p.put("allocation",units(p.get("allocation")));
        var available=balances((String)p.get("shop_id"),(String)p.get("sku"));
        var related=s.db.queryForList("""
            select p.id,p.shop_id,p.sku,p.spec,p.draft,p.draft_version,sh.market,sh.name,sh.enabled,
                l.connection_id,l.sku_id,l.pools,l.allocation from listing_inventory l
            join product p on p.tenant=l.tenant and p.id=l.product_id
            join task t on t.tenant=p.tenant and t.id=p.task_id
            join shop sh on sh.tenant=p.tenant and sh.id=p.shop_id
            where l.tenant=? and l.group_code=? and p.shop_id in (
            """+VISIBLE_SHOPS+") and "+s.scope(actor,"product","t.owner_login")+" order by p.shop_id,p.id",
            tenant,p.get("group_code"),tenant,actor);
        var now=Instant.now();
        for (var item:related) {
            var pools=s.decode(item.remove("pools"),POOLS);
            var saved=units(item.get("allocation"));
            item.put("allocation",saved);
            summary.accumulate(saved);
            var draft=item.remove("draft");
            if (draft!=null) item.put("title",s.decode(draft,new TypeReference<Map<String,Object>>(){}).get("title"));
            var remaining=new HashSet<>(pools.keySet());
            var stock=new ArrayList<Map<String,Object>>();
            var rows=product.equals(item.get("id"))?available:balances((String)item.get("shop_id"),(String)item.get("sku"));
            if (!Boolean.TRUE.equals(item.get("enabled"))) summary.issues.add("关联店铺已停用");
            for (var row:rows) {
                if (!row.get("connection_id").equals(item.get("connection_id")) || !row.get("sku_id").equals(item.get("sku_id"))) continue;
                String warehouse=(String)row.get("warehouse_id");
                var pool=pools.get(warehouse);
                if (!remaining.remove(warehouse)) { summary.issues.add("新增仓库未指定库存池"); continue; }
                row.put("pool",pool);stock.add(row);
                summary.include(pool,((Number)row.get("available_qty")).longValue(),(String)row.get("source_mode"),
                        ((Timestamp)row.get("observed_at")).toInstant(),now);
            }
            if (!remaining.isEmpty()) summary.issues.add("连接停用或最新批次缺少已关联仓库");
            item.put("stock",stock);
        }
        var result=new LinkedHashMap<String,Object>();
        result.put("link",p);result.put("available",available);result.put("sites",related);
        result.put("issues",summary.issues);result.put("poolCount",summary.pools.size());result.put("total",summary.total());
        if (p.get("group_code")!=null && s.rbac.has(tenant,actor,"ecom:product:allocate")) {
            boolean complete=s.db.queryForObject("select count(*) from listing_inventory where tenant=? and group_code=?",
                    Integer.class,tenant,p.get("group_code"))==related.size();
            result.put("complete",complete);
            if (complete && summary.total()!=null) {
                var free=new TreeMap<String,Long>();
                summary.pools.keySet().forEach(pool->free.put(pool,summary.free(pool)));
                result.put("free",free);
            }
        }
        return result;
    }
}
