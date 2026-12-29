package cn.ecom.pilot;

import org.springframework.security.access.prepost.PreAuthorize;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.time.LocalDate;
import java.util.*;
import java.util.function.Supplier;

@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/tiktok")
class PlatformSyncApi {
    record Binding(@NotBlank @Pattern(regexp="DEMO|LIVE") String mode,@NotNull LocalDate startDate,boolean scheduled) {}
    record Start(@NotNull UUID requestId,LocalDate from) {}
    record Check(@NotBlank String run,LocalDate day,String orderBook,String stockBook,boolean follow) {}
    record Decision(@Min(0) int version,@NotBlank @Pattern(regexp="REVIEWED|OPEN") String state,@NotBlank @Size(max=600) String note) {}
    private final Store s;
    private final PlatformSync sync;
    private final PlatformReconciliation recon;
    private final SellerSettlements finance;
    private final SettlementWatches watches;
    PlatformSyncApi(Store s,PlatformSync sync,PlatformReconciliation recon,SellerSettlements finance,SettlementWatches watches) {
        this.watches=watches;
        this.s=s; this.sync=sync; this.recon=recon; this.finance=finance;
    }
    private <T> T access(String tenant,String shop,Principal user,boolean write,Supplier<T> body) {
        return s.feature(tenant,user.getName(),shop,write,"diagnosis",()->{
            s.checkShop(user.getName(),shop);
            if (write && !Boolean.TRUE.equals(s.one("select enabled from shop where tenant=? and id=?",tenant,shop).get("enabled"))) throw Store.conflict("店铺已停用");
            return body.get();
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping Object sources(@PathVariable String tenant,@PathVariable String shop,Principal user) {
        return access(tenant,shop,user,false,()->sync.sources(shop));
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:connect')")
    @PutMapping Object configure(@PathVariable String tenant,@PathVariable String shop,Principal user,@Valid @RequestBody Binding in) {
        return access(tenant,shop,user,true,()->sync.configure(shop,user.getName(),in.mode,in.startDate,true,in.scheduled));
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:connect')")
    @DeleteMapping("/{connection}") void disable(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,Principal user) {
        access(tenant,shop,user,true,()->{ sync.disable(shop,connection,user.getName()); return null; });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping("/{connection}") Object dashboard(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,Principal user) {
        return access(tenant,shop,user,false,()->{
            var source=sync.connection(shop,connection);
            var reports=s.db.queryForList("""
                select p.id,p.run_id,p.business_date,p.created_at,p.actor from platform_recon p join platform_sync r on r.tenant=p.tenant and r.id=p.run_id
                where p.tenant=? and r.connection_id=? order by p.created_at desc limit 100
                """,tenant,connection);
            var runs=s.db.queryForList("select "+PlatformSync.RUN_FIELDS+" from platform_sync where tenant=? and connection_id=? order by seq desc limit 100",tenant,connection);
            var latest=s.db.queryForList("select id from platform_sync where tenant=? and connection_id=? and state='SUCCEEDED' order by seq desc limit 1",String.class,tenant,connection);
            return Map.of("watches",watches.active(connection),"runs",runs,"reports",reports,"published",latest.isEmpty()?"":latest.getFirst(),
                    "follow",Objects.toString(source.get("follow_report"),""),"checked",Objects.toString(source.get("checked_run"),""),
                    "checkError",Objects.toString(source.get("check_error"),""));
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:run')")
    @PostMapping("/{connection}/runs") Object start(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,Principal user,@Valid @RequestBody Start in) {
        return access(tenant,shop,user,true,()->Map.of("id",sync.enqueue(shop,connection,user.getName(),in.requestId.toString(),in.from)));
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping("/{connection}/runs") Object older(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                                                  Principal user,@RequestParam long before) {
        return access(tenant,shop,user,false,()->{
            sync.connection(shop,connection);
            return s.db.queryForList("select "+PlatformSync.RUN_FIELDS+" from platform_sync where tenant=? and connection_id=? "
                    +"and state='SUCCEEDED' and seq<? order by seq desc limit 50",tenant,connection,before);
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping("/{connection}/runs/{run}") Object run(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,@PathVariable String run,Principal user) {
        return access(tenant,shop,user,false,()->{ sync.connection(shop,connection); return recon.run(connection,run); });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping("/{connection}/runs/{run}/{kind}") Object facts(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,@PathVariable String run,
                          @PathVariable String kind,Principal user,@RequestParam(defaultValue="0") int offset,@RequestParam(defaultValue="25") int size) {
        return access(tenant,shop,user,false,()->{ sync.connection(shop,connection); bounds(offset,size); return recon.facts(connection,run,kind,offset,size); });
    }
    record Watch(@NotNull Boolean enabled) {}
    @PreAuthorize("@ss.hasPermission('ecom:sync:track')")
    @PutMapping(SETTLEMENTS+"/{batch}/watch")
    Object watch(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,@PathVariable String run,
                 @PathVariable String batch,Principal user,@Valid @RequestBody Watch in) {
        return access(tenant,shop,user,true,()->Map.of("id",watches.set(sync.connection(shop,connection),run,batch,user.getName(),in.enabled)));
    }
    record SettlementStart(@NotNull UUID requestId,@NotNull LocalDate day,@Size(max=64) String bookId) {}
    private static final String SETTLEMENTS="/{connection}/runs/{run}/settlements";
    @PreAuthorize("@ss.hasPermission('ecom:sync:run')")
    @PostMapping(SETTLEMENTS)
    Object startSettlement(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,@PathVariable String run,
                           Principal user,@Valid @RequestBody SettlementStart in) {
        return access(tenant,shop,user,true,()->Map.of("id",finance.start(sync.connection(shop,connection),run,user.getName(),
                in.requestId.toString(),in.day,in.bookId)));
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping(SETTLEMENTS)
    Object settlements(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,@PathVariable String run,Principal user) {
        return access(tenant,shop,user,false,()->{
            sync.connection(shop,connection); recon.published(connection,run);
            return finance.history(run);
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping(SETTLEMENTS+"/{batch}")
    Object settlement(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,@PathVariable String run,
                      @PathVariable String batch,Principal user,@RequestParam(defaultValue="0") int offset,@RequestParam(defaultValue="25") int size) {
        return access(tenant,shop,user,false,()->{
            sync.connection(shop,connection); recon.published(connection,run); bounds(offset,size);
            return finance.detail(run,batch,offset,size);
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:review')")
    @PutMapping(SETTLEMENTS+"/{batch}/review")
    void reviewSettlement(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,@PathVariable String run,
                          @PathVariable String batch,@RequestParam String order,Principal user,@Valid @RequestBody Decision in) {
        access(tenant,shop,user,true,()->{
            sync.connection(shop,connection); recon.published(connection,run);
            finance.review(run,batch,order,user.getName(),in.version,in.state,in.note.strip());
            return null;
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:review')")
    @PostMapping("/{connection}/reports") Object reconcile(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,Principal user,@Valid @RequestBody Check in) {
        return access(tenant,shop,user,true,()->{
            var c=sync.connection(shop,connection);
            String report=recon.reconcile(c,in.run,in.day,in.orderBook,in.stockBook,user.getName());
            if (in.follow) s.db.update("update platform_connection set follow_report=?,checked_run=?,check_error=null where tenant=? and id=?",report,in.run,tenant,connection);
            return Map.of("id",report);
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping("/{connection}/runs/{run}/reports") Object versions(@PathVariable String tenant,@PathVariable String shop,
            @PathVariable String connection,@PathVariable String run,Principal user,@RequestParam(defaultValue="0") int offset,
            @RequestParam(defaultValue="25") int size) {
        return access(tenant,shop,user,false,()->{
            bounds(offset,size);
            sync.connection(shop,connection);
            recon.published(connection,run);
            var total=s.db.queryForObject("select count(*) from platform_recon where tenant=? and run_id=?",Integer.class,tenant,run);
            var rows=s.db.queryForList("select id,run_id,business_date,created_at from platform_recon where tenant=? and run_id=? "
                    +"order by created_at desc,id desc limit ? offset ?",tenant,run,size,offset);
            return Map.of("total",total,"rows",rows);
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:review')")
    @DeleteMapping("/{connection}/follow") void unfollow(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,Principal user) {
        access(tenant,shop,user,true,()->{ sync.connection(shop,connection);
            s.db.update("update platform_connection set follow_report=null,checked_run=null,check_error=null where tenant=? and id=?",tenant,connection);
            return null; });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping("/{connection}/reports/{id}") Object report(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,@PathVariable String id,Principal user,
                @RequestParam(defaultValue="ALL") String filter,@RequestParam(defaultValue="0") int offset,@RequestParam(defaultValue="25") int size) {
        return access(tenant,shop,user,false,()->{ sync.connection(shop,connection); bounds(offset,size); return recon.details(connection,id,filter,offset,size); });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping("/{connection}/reports/{id}/lines/{line}") Object history(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                                @PathVariable String id,@PathVariable int line,Principal user) {
        return access(tenant,shop,user,false,()->{ sync.connection(shop,connection); return recon.history(connection,id,line); });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:review')")
    @PutMapping("/{connection}/reports/{id}/lines/{line}") void review(@PathVariable String tenant,@PathVariable String shop,@PathVariable String connection,
                                @PathVariable String id,@PathVariable int line,Principal user,@Valid @RequestBody Decision in) {
        access(tenant,shop,user,true,()->{ sync.connection(shop,connection); recon.review(connection,id,line,in.version,in.state,in.note.strip(),user.getName()); return null; });
    }
    private void bounds(int offset,int size) { if (offset<0 || size<1 || size>100) throw Store.bad("分页参数无效"); }
}
