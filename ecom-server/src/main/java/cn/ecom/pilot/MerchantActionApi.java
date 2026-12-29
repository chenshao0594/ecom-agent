package cn.ecom.pilot;

import org.springframework.security.access.prepost.PreAuthorize;

import jakarta.validation.Valid;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.security.Principal;
import java.util.Map;
import static cn.ecom.pilot.MerchantActions.*;

@RestController
@RequestMapping("/api/w/{tenant}/shops/{shop}/actions")
class MerchantActionApi {
    private final MerchantActions actions;
    MerchantActionApi(MerchantActions actions) { this.actions=actions; }
    private Context ctx(String tenant,String shop,Principal principal) { return new Context(tenant,shop,principal.getName()); }
    @PreAuthorize("@ss.hasPermission('ecom:action:query')")
    @GetMapping Object list(@PathVariable String tenant,@PathVariable String shop,Principal user,@RequestParam(defaultValue="0") int offset) {
        if (offset<0) throw Store.bad("分页起点无效");
        return actions.overview(ctx(tenant,shop,user),offset);
    }
    @PreAuthorize("@ss.hasPermission('ecom:action:create')")
    @PostMapping("/listing-preview") Object preview(@PathVariable String tenant,@PathVariable String shop,Principal user,@Valid @RequestBody Preview body) {
        return actions.preview(ctx(tenant,shop,user),body);
    }
    @PreAuthorize("@ss.hasPermission('ecom:action:create')")
    @PostMapping Object create(@PathVariable String tenant,@PathVariable String shop,Principal user,@Valid @RequestBody Proposal proposal) {
        return Map.of("id",actions.propose(ctx(tenant,shop,user),proposal));
    }
    @PreAuthorize("@ss.hasPermission('ecom:action:query')")
    @GetMapping("/{id}") Object get(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,Principal user) {
        return actions.detail(ctx(tenant,shop,user),id);
    }
    @PreAuthorize("#decision == 'cancel' ? @ss.hasAnyPermissions('ecom:action:create','ecom:action:approve') : @ss.hasPermission('ecom:action:approve')")
    @PostMapping("/{id}/{decision:approve|reject|cancel}") void decide(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,
            @PathVariable String decision,Principal user,@Valid @RequestBody Decision body) {
        actions.decide(ctx(tenant,shop,user),id,decision,body);
    }
    @PreAuthorize("@ss.hasPermission('ecom:action:execute')")
    @PostMapping("/{id}/execute") void execute(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,Principal user) {
        actions.execute(ctx(tenant,shop,user),id);
    }
    @PreAuthorize("@ss.hasPermission('ecom:action:execute')")
    @PostMapping("/{id}/verify") void verify(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,Principal user) {
        actions.verify(ctx(tenant,shop,user),id);
    }
    @PreAuthorize("@ss.hasPermission('ecom:action:review')")
    @PostMapping("/{id}/review") void review(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,Principal user,@Valid @RequestBody Outcome effect) {
        actions.review(ctx(tenant,shop,user),id,effect);
    }
    @PreAuthorize("@ss.hasPermission('ecom:action:export')")
    @GetMapping("/{id}/{type:order|receipt-template}.csv")
    ResponseEntity<String> document(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,@PathVariable String type,Principal user) {
        String csv=actions.export(ctx(tenant,shop,user),id,type.equals("receipt-template"));
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/csv;charset=UTF-8")).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(type+"-"+id+".csv").build().toString()).body(csv);
    }
    @PreAuthorize("@ss.hasPermission('ecom:action:review')")
    @PostMapping("/{id}/receipt") void receipt(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,Principal user,
            @RequestParam int version,@RequestParam MultipartFile file) {
        actions.receipt(ctx(tenant,shop,user),id,version,ActionReceipt.read(file));
    }
}
