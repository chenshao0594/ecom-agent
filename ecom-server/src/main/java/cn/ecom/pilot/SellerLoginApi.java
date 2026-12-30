package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.security.access.prepost.PreAuthorize;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.security.Principal;
import java.time.Duration;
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
    private final DesktopRouting routes;
    private final HttpClient health=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    SellerLoginApi(Store s,SellerLogin login,DesktopRouting routes) {
        this.s=s; this.login=login; this.routes=routes;
    }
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
    @PreAuthorize("@ss.hasPermission('ecom:sync:query')")
    @GetMapping(PUBLIC+"/history/{id}")
    Object history(@PathVariable String tenant,@PathVariable String shop,@PathVariable UUID id,Principal user) {
        // Historical links are read only, even for the owner of an active desktop.
        return scoped(tenant,shop,user,false,()->s.one("""
            select id,actor,source_mode,market,state,message,created_at,finished_at,login_zone,login_locale,
                timestampdiff(microsecond,created_at,finished_at)/1000 as elapsed_ms
            from seller_login where tenant=? and shop_id=? and id=?""",tenant,shop,id.toString()));
    }
    record Status(String state,Boolean sandbox,boolean dedicated) {}
    record Readiness(String state,Boolean sandbox) {}
    private static final Readiness OFFLINE=new Readiness("OFFLINE",null);
    static Readiness decodeReadiness(JsonNode reply) {
        if (reply==null || !"ok".equals(reply.path("status").textValue()) || !"seller".equals(reply.path("role").textValue())
                || !reply.path("busy").isBoolean() || !reply.path("polling").isBoolean() || !reply.path("chromiumSandbox").isBoolean())
            return OFFLINE;
        // The worker intentionally stops claiming jobs when all displays are in use.
        String state=reply.get("busy").booleanValue()?"BUSY":reply.get("polling").booleanValue()?"READY":"POLLING_LOST";
        return new Readiness(state,reply.get("chromiumSandbox").booleanValue());
    }
    private Readiness probeDesktop(String tenant) {
        try {
            var request=HttpRequest.newBuilder(URI.create(routes.url(tenant)).resolve("/health"))
                    .timeout(Duration.ofMillis(1600)).GET().build();
            var response=health.send(request,HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode()!=200 || response.body().length>4096) return OFFLINE;
            var result=s.json.readTree(response.body());
            if (result==null || !result.path("workspace").asText("").equalsIgnoreCase(routes.dedicated(tenant)?tenant:""))
                return OFFLINE;
            return decodeReadiness(result);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return OFFLINE;
        } catch (IOException | IllegalArgumentException unavailable) { return OFFLINE; }
    }
    @PreAuthorize("@ss.hasPermission('ecom:sync:query') and @ss.hasPermission('ecom:sync:login') and @ss.hasPermission('ecom:sync:connect')")
    @GetMapping(PUBLIC+"/readiness")
    Status readiness(@PathVariable String tenant,@PathVariable String shop,Principal user) {
        // Opt-in only. Do not hold a transaction during the call or block ordinary status, login or stop.
        scoped(tenant,shop,user,false,()->true);
        var result=probeDesktop(tenant);
        return scoped(tenant,shop,user,false,()->new Status(result.state,result.sandbox,routes.dedicated(tenant)));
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
            ticket.put("path",routes.path(tenant,session.desktopPath()));
            return ticket;
        });
    }
    @PostMapping(INTERNAL+"/claim")
    Object claim(@RequestBody(required=false) List<String> full,Principal worker) {
        return login.claim(full==null?List.of():full,routes.queue(worker));
    }
    @PostMapping(JOB+"/{event:opened|scope|recover|ready|blocked|denied|invalid|unsupported|unavailable|configuration|throttled|restricted}")
    Object event(Principal worker,@PathVariable String tenant,@PathVariable String id,@PathVariable String run,@PathVariable String event) {
        routes.check(worker,tenant);
        return login.desktop(new SellerLogin.Ref(tenant,id,run),event);
    }
    @PostMapping(JOB+"/ticket")
    Object ticket(Principal worker,@PathVariable String tenant,@PathVariable String id,@PathVariable String run,@Valid @RequestBody Ticket body) {
        routes.check(worker,tenant);
        return login.ticket(new SellerLogin.Ref(tenant,id,run),body.ticket.toString(),body.session,body.connect);
    }
    @PostMapping(JOB+"/complete")
    void complete(Principal worker,@PathVariable String tenant,@PathVariable String id,@PathVariable String run,@Valid @RequestBody Callback body) {
        routes.check(worker,tenant);
        login.complete(new SellerLogin.Ref(tenant,id,run),body.state.toString(),body.code);
    }
}
