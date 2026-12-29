package cn.ecom.pilot;

import org.springframework.security.access.prepost.PreAuthorize;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.*;
import java.util.function.Supplier;


@RestController
class SellerLoginApi {
    private static final String PUBLIC="/api/w/{tenant}/shops/{shop}/tiktok/login";
    private static final String INTERNAL="/internal/computer/desktop";
    private static final String JOB=INTERNAL+"/{tenant}/{id}/{run}";
    record Start(@NotNull UUID requestId,@NotNull @Pattern(regexp="DEMO|LIVE") String mode) {}
    record Ticket(@NotNull UUID ticket,@NotNull @Pattern(regexp="[a-f0-9]{64}") String session,boolean connect) {}
    record Callback(@NotNull UUID state,@NotBlank @Size(max=4096) String code) {}
    private final Store s;
    private final SellerLogin login;
    SellerLoginApi(Store s,SellerLogin login) { this.s=s; this.login=login; }
    private <T> T scoped(String tenant,String shop,Principal user,boolean write,Supplier<T> body) {
        return s.feature(tenant,user.getName(),shop,write,"browser",()->{
            s.require(tenant,user.getName(),"diagnosis");
            s.checkShop(user.getName(),shop);
            return body.get();
        });
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping(PUBLIC)
    Object status(@PathVariable String tenant,@PathVariable String shop,Principal user,@AuthenticationPrincipal LoginUser session) {
        return scoped(tenant,shop,user,false,()->login.status(shop,user.getName(),session.sessionHash()));
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:login')")
    @PostMapping(PUBLIC)
    Object start(@PathVariable String tenant,@PathVariable String shop,Principal user,@AuthenticationPrincipal LoginUser session,@Valid @RequestBody Start body) {
        return scoped(tenant,shop,user,true,()->login.start(shop,user.getName(),session.sessionHash(),body.mode,body.requestId.toString()));
    }
    @PreAuthorize("#command == 'ticket' ? @ss.hasPermission('ecom:sync:query') : @ss.hasPermission('ecom:sync:login')")
    @PostMapping(PUBLIC+"/{id}/{command:ticket|takeover|pause|resume|return|stop}")
    Object action(@PathVariable String tenant,@PathVariable String shop,@PathVariable String id,@PathVariable String command,
                  Principal user,@AuthenticationPrincipal LoginUser session) {
        return scoped(tenant,shop,user,!command.equals("ticket"),()->{
            if (command.equals("ticket")) s.lockWorkspace(tenant);
            var result=login.action(shop,user.getName(),session.sessionHash(),id,command);
            if (!command.equals("ticket")) return result;
            var ticket=new java.util.LinkedHashMap<String,Object>(result);
            ticket.put("path",session.desktopPath());
            return ticket;
        });
    }
    @PostMapping(INTERNAL+"/claim")
    Object claim(@RequestBody(required=false) List<String> full) { return login.claim(full==null?List.of():full); }
    @PostMapping(JOB+"/{event:opened|scope|recover|ready|blocked|denied|invalid|unsupported|unavailable}")
    Object event(@PathVariable String tenant,@PathVariable String id,@PathVariable String run,@PathVariable String event) {
        return login.desktop(new SellerLogin.Ref(tenant,id,run),event);
    }
    @PostMapping(JOB+"/ticket")
    Object ticket(@PathVariable String tenant,@PathVariable String id,@PathVariable String run,@Valid @RequestBody Ticket body) {
        return login.ticket(new SellerLogin.Ref(tenant,id,run),body.ticket.toString(),body.session,body.connect);
    }
    @PostMapping(JOB+"/complete")
    void complete(@PathVariable String tenant,@PathVariable String id,@PathVariable String run,@Valid @RequestBody Callback body) {
        login.complete(new SellerLogin.Ref(tenant,id,run),body.state.toString(),body.code);
    }
}
