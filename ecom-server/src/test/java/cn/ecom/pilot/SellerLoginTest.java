package cn.ecom.pilot;

import java.net.URI;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static cn.ecom.pilot.Store.id;
import static cn.ecom.pilot.TikTokShop.digest;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
class SellerLoginTest {
    @Autowired Store s;
    @Autowired SellerLogin login;
    @Autowired TenantService tenants;
    @Autowired OAuth2TokenService tokens;
    @Autowired PlatformSync sync;
    @MockitoBean TikTokShop api;
    final String tenant=id(), session=digest(id());
    final TikTokShop.Account account=new TikTokShop.Account("seller-1","app","secret","token",URI.create("https://demo.invalid"),true);
    String job,nonce;
    SellerLogin.Ref ref;

    @BeforeEach void setup() {
        s.db.update("insert into workspace(id,name,concurrency) values(?,?,1)",tenant,tenant);
        tenants.save(tenant,tenant,null,true);
        long org=tenants.idFor(tenant);
        tenants.createUser(org,tenant,"unusable",false,"ADMIN");
        long user=s.db.queryForObject("select id from system_users where tenant_id=? and username=?",Long.class,org,tenant);
        s.scoped(tenant,()->tokens.createAccessToken(new LoginUser(user,org,tenant,tenant,"ADMIN",1,session)));
        s.db.update("insert into membership(tenant,login,role) values(?,?,'ADMIN')",tenant,tenant);
        s.db.update("insert into shop(tenant,id,name,market,source_key,time_zone) values(?,'us','店铺','US','','UTC')",tenant);
        when(api.modes(tenant,"us")).thenReturn(List.of("DEMO"));
        when(api.account(tenant,"us","US","DEMO")).thenReturn(account);
        when(api.authorize(account,"US")).thenReturn("cipher");
    }
    String start(String key) {
        return s.scoped(tenant,()->login.start("us",tenant,session,"DEMO",key)).get("id");
    }
    Map<String,?> action(String command) {
        return s.scoped(tenant,()->login.action("us",tenant,session,job,command));
    }
    String status() { return (String)s.one("select state from seller_login where tenant=? and id=?",tenant,job).get("state"); }
    @Test void loginHistoryCanReachPastTheLastFiveWithoutExposingSessionOrGrant() {
        var history=new SellerLoginApi(s,login,new DesktopRouting("","shared","private","",""));
        var usage=new OperationUsage(s);
        String first=null;
        for (int i=0;i<6;i++) {
            job=start(id());
            if (i==0) first=job;
            action("stop");
        }
        UUID selected=UUID.fromString(first);
        assertThat(loginStatus()).doesNotContain(first);
        assertThat(usage.logins(tenant,()->tenant,"us",0).toString()).contains("login~"+first,"elapsed_ms","STOPPED").doesNotContain(session);
        assertThat(history.history(tenant,"us",selected,()->tenant).toString())
            .contains(first,"STOPPED","elapsed_ms").doesNotContain("session","token","remote_id","nonce","request_key","config_hash");
        assertThatThrownBy(()->history.history(tenant,"us",UUID.randomUUID(),()->tenant)).hasMessageContaining("404");
        assertThatThrownBy(()->history.history(tenant,"other",selected,()->tenant)).isInstanceOf(RuntimeException.class);
    }
    private String loginStatus() {return s.scoped(tenant,()->login.status("us",tenant,session)).toString();}

    @Test void reservedWorkspaceCannotFallBackToASharedDesktop() {
        var routes=new DesktopRouting(tenant,"http://shared","http://dedicated","x".repeat(32),"");
        job=start(id());
        assertThat(login.claim(List.of(),routes.queue(()->DesktopRouting.SHARED))).isEmpty();
        assertThat(login.claim(List.of(),new DesktopRouting.Queue(true,List.of("other")))).isEmpty();
        assertThat(status()).isEqualTo("QUEUED");
        assertThatThrownBy(()->routes.check(()->DesktopRouting.SHARED,tenant)).hasMessageContaining("403");
        assertThatThrownBy(()->routes.check(()->DesktopRouting.PRIVATE,"other")).hasMessageContaining("403");
        routes.check(()->DesktopRouting.PRIVATE,tenant);
        assertThat(routes.path(tenant,"/desktop/channel")).isEqualTo("/private-desktop/channel");
        assertThat(routes.path("other","/desktop/channel")).isEqualTo("/desktop/channel");
        assertThat(login.claim(List.of(),routes.queue(()->DesktopRouting.PRIVATE)).get("id")).isEqualTo(job);
        action("stop");
    }
    @Test void twoPrivateWorkersCannotClaimOrCompleteEachOthersJobs() {
        String slot="0123456789abcdef",a="a".repeat(32),b="b".repeat(32);
        String spec=slot+":"+tenant+":"+a+",aaaaaaaaaaaaaaaa:other:"+b;
        var routes=new DesktopRouting("","http://shared","http://private","",spec);
        var first=routes.authenticate("Bearer "+a);
        var second=routes.authenticate("Bearer "+b);
        assertThat(routes.authenticate("Bearer missing")).isNull();
        assertThat(routes.url(tenant)).isEqualTo("http://seller-private-"+slot+":8102");
        assertThat(routes.path(tenant,"/desktop/id")).isEqualTo("/private-desktop-"+slot+"/id");
        assertThatThrownBy(()->routes.validateKeys(b)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new DesktopRouting("","shared","private","",spec.replace("other",tenant.toUpperCase())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new DesktopRouting("","shared","private","",spec.replace(b,a)))
                .isInstanceOf(IllegalArgumentException.class);
        job=start(id());
        assertThat(login.claim(List.of(),routes.queue(()->DesktopRouting.SHARED))).isEmpty();
        assertThat(login.claim(List.of(),routes.queue(()->second))).isEmpty();
        assertThatThrownBy(()->routes.check(()->second,tenant)).hasMessageContaining("403");
        routes.check(()->first,tenant);
        assertThat(login.claim(List.of(),routes.queue(()->first)).get("id")).isEqualTo(job);
        action("stop");
    }
    @Test void queuedDesktopHasNoWorkerHeartbeatUntilClaim() {
        job=start(id());
        s.db.update("update seller_login set heartbeat=timestampadd(second,-1,current_timestamp) where tenant=?",tenant);
        login.reap();
        assertThat(status()).isEqualTo("QUEUED");
        assertThat(login.claim(java.util.List.of(),new DesktopRouting.Queue(false,List.of())).get("id")).isEqualTo(job);
        s.db.update("update seller_login set heartbeat=timestampadd(second,-1,current_timestamp) where tenant=?",tenant);
        login.reap();
        assertThat(status()).isEqualTo("STOPPED");
    }
    @Test void desktopReadinessDistinguishesLostPollingAndFullCapacityWithoutReturningWorkerData() {
        var reply=s.json.createObjectNode().put("role","seller").put("status","ok").put("chromiumSandbox",true)
                .put("busy",false).put("polling",true).put("private","discard");
        var ready=SellerLoginApi.decodeReadiness(reply);
        assertThat(ready.state()).isEqualTo("READY");
        assertThat(ready.sandbox()).isTrue();
        assertThat(s.encode(ready)).doesNotContain("private","discard","role","polling","busy");
        assertThat(SellerLoginApi.decodeReadiness(reply.put("polling",false)).state()).isEqualTo("POLLING_LOST");
        assertThat(SellerLoginApi.decodeReadiness(reply.put("busy",true)).state()).isEqualTo("BUSY");
        for (var invalid:List.of(reply.deepCopy().put("role","research"),reply.deepCopy().put("status","error"),
                reply.deepCopy().put("busy",1),reply.deepCopy().put("polling","true"),reply.deepCopy().putNull("chromiumSandbox"))) {
            var offline=SellerLoginApi.decodeReadiness(invalid);
            assertThat(offline.state()).isEqualTo("OFFLINE");
            assertThat(offline.sandbox()).isNull();
        }
    }
    @Test void liveLanguageOverrideMustMatchShopMarketAndIsBoundToTheClaim(@TempDir Path dir) throws Exception {
        var auth=new SellerOAuth(s,dir.toString());
        var service=new SellerLogin(s,api,auth,sync);
        var settings=new HashMap<>(Map.of("appKey","key","appSecret","secret","shopId","12345","market","BE",
                "openId","expected","serviceId","42","redirectUri","https://merchant.example/callback",
                "encryptionKey",Base64.getEncoder().encodeToString(new byte[32])));
        var file=Files.createDirectory(dir.resolve(tenant)).resolve("us.login.json");
        Files.writeString(file,s.encode(settings));
        assertThat(auth.live(tenant,"us","BE").locale()).isEqualTo("nl-BE");
        for (String invalid:List.of("fr-FR","zz-BE","fr_BE","","fr-BE,fr")) {
            settings.put("locale",invalid);
            Files.writeString(file,s.encode(settings));
            assertThatThrownBy(()->auth.live(tenant,"us","BE")).hasMessageContaining("配置无效");
        }
        s.db.update("update shop set market='BE',time_zone='Europe/Brussels' where tenant=?",tenant);
        settings.put("locale","fr-BE");
        Files.writeString(file,s.encode(settings));
        job=s.scoped(tenant,()->service.start("us",tenant,session,"LIVE",id())).get("id");
        var claim=service.claim(List.of(),new DesktopRouting.Queue(false,List.of()));
        assertThat(claim.get("id")).isEqualTo(job);
        assertThat(claim.get("region")).isEqualTo(Map.of("locale","fr-BE","zone","Europe/Brussels"));
        s.scoped(tenant,()->service.action("us",tenant,session,job,"stop"));
    }
    @Test void loginUsesShopLocaleAndRejectsChangedTimeZone() {
        assertThat(SellerLogin.locale("GB")).isEqualTo("en-GB");
        assertThat(SellerLogin.locale("JP")).isEqualTo("ja-JP");
        assertThat(SellerLogin.locale("DE")).isEqualTo("de-DE");
        open();
        s.db.update("update shop set time_zone='America/Los_Angeles' where tenant=?",tenant);
        assertThatThrownBy(()->login.desktop(ref,"scope")).hasMessageContaining("失效");
    }
    void open() {
        String key=id();
        job=start(key);
        assertThat(start(key)).isEqualTo(job);
        assertThatThrownBy(()->start(id())).hasMessageContaining("已有登录任务");
        assertThat(login.claim(java.util.List.of(tenant),new DesktopRouting.Queue(false,List.of()))).isEmpty();
        var claim=login.claim(java.util.List.of("other"),new DesktopRouting.Queue(false,List.of()));
        assertThat(claim.get("id")).isEqualTo(job);
        assertThat(claim.get("region")).isEqualTo(Map.of("locale","en-US","zone","UTC"));
        nonce=(String)claim.get("nonce");
        ref=new SellerLogin.Ref(tenant,job,(String)claim.get("run"));
        login.desktop(ref,"opened");
    }
    void handBack() {
        open();
        action("takeover");
        assertThatThrownBy(()->action("return")).hasMessageContaining("当前阶段");
        login.desktop(ref,"ready");
        action("return");
    }
    @Test void expiredLoginCannotKeepControllingDesktop() {
        open();
        action("takeover");
        var ticket=(String)action("ticket").get("ticket");
        login.ticket(ref,ticket,session,true);
        s.db.update("update system_oauth2_session set refresh_expires_time=current_timestamp(6) where session_hash=?",session);
        assertThatThrownBy(()->login.ticket(ref,ticket,session,false)).hasMessageContaining("桌面已失效");
        login.reap();
        assertThat(status()).isEqualTo("STOPPED");
    }
    @Test void ticketBindsOwnerSessionRunStageAndSingleUse() {
        open();
        String token=(String)action("ticket").get("ticket");
        assertThatThrownBy(()->login.ticket(ref,token,digest(id()),true)).hasMessageContaining("404");
        assertThatThrownBy(()->login.ticket(new SellerLogin.Ref(tenant,job,id()),token,session,true)).hasMessageContaining("404");
        assertThat(login.ticket(ref,token,session,true)).containsEntry("permission","VIEW");
        assertThatThrownBy(()->login.ticket(ref,token,session,true)).hasMessageContaining("票据不可用");
        assertThatThrownBy(()->s.scoped(tenant,()->login.action("us",tenant,digest(id()),job,"takeover"))).hasMessageContaining("403");
        action("takeover");
        assertThatThrownBy(()->login.ticket(ref,token,session,false)).hasMessageContaining("票据不可用");
        String control=(String)action("ticket").get("ticket");
        assertThat(login.ticket(ref,control,session,true)).containsEntry("permission","CONTROL");
        action("pause");
        assertThat(status()).isEqualTo("SUSPENDED");
        assertThatThrownBy(()->action("ticket")).hasMessageContaining("当前阶段");
        action("resume");
        String fresh=(String)action("ticket").get("ticket");
        assertThatThrownBy(()->login.ticket(ref,control,session,false)).hasMessageContaining("404");
        s.db.update("update seller_desktop_ticket set expires_at=? where tenant=?",java.sql.Timestamp.from(Instant.now().minusSeconds(1)),tenant);
        assertThatThrownBy(()->login.ticket(ref,fresh,session,true)).hasMessageContaining("票据不可用");
        action("stop");
        assertThat(status()).isEqualTo("STOPPED");
        assertThatThrownBy(()->login.desktop(ref,"scope")).hasMessageContaining("失效");
        assertThat(s.db.queryForList("select reason from access_log where tenant=?",tenant).toString())
                .doesNotContain(token,control,fresh,session,nonce);
    }
    @Test void workerReconnectRevokesPendingAndConsumedTicketsAndRequiresExplicitResume() {
        open();
        String view=(String)action("ticket").get("ticket");
        assertThat(login.desktop(ref,"recover")).containsEntry("state","WAITING");
        assertThatThrownBy(()->login.ticket(ref,view,session,true)).hasMessageContaining("404");
        action("takeover");
        String old=(String)action("ticket").get("ticket");
        login.ticket(ref,old,session,true);
        assertThat(login.desktop(ref,"recover")).containsEntry("state","SUSPENDED");
        assertThat(login.desktop(ref,"recover")).containsEntry("state","SUSPENDED");
        assertThatThrownBy(()->action("ticket")).hasMessageContaining("当前阶段");
        action("resume");
        assertThatThrownBy(()->login.ticket(ref,old,session,false)).hasMessageContaining("404");
        String fresh=(String)action("ticket").get("ticket");
        assertThat(login.ticket(ref,fresh,session,true)).containsEntry("permission","CONTROL");
        action("stop");
        assertThatThrownBy(()->login.desktop(ref,"recover")).hasMessageContaining("失效");
    }
    @Test void revokingQueryAloneClosesAnActiveControlChannel() {
        long org=tenants.idFor(tenant);
        s.db.update("delete from system_user_role where tenant_id=?",org);
        s.rbac.bindInitial(org,tenant,"OPERATOR");
        s.db.update("""
            insert into system_role_menu(tenant_id,role_id,menu_id)
            select r.tenant_id,r.id,m.id from system_role r cross join system_menu m
            where r.tenant_id=? and r.code='operator' and m.permission in ('ecom:sync:login','ecom:sync:connect')
            """,org);
        open();
        action("takeover");
        String ticket=(String)action("ticket").get("ticket");
        login.ticket(ref,ticket,session,true);
        s.db.update("""
            delete from system_role_menu where tenant_id=? and menu_id in
            (select id from system_menu where permission='ecom:sync:query')
            """,org);
        assertThatThrownBy(()->login.ticket(ref,ticket,session,false)).hasMessageContaining("失效");
        assertThatThrownBy(()->login.desktop(ref,"recover")).hasMessageContaining("失效");
        login.reap();
        assertThat(status()).isEqualTo("STOPPED");
    }
    @Test void onlyVerifiedCallbackCanCreateOneReadOnlyConnection() {
        handBack();
        assertThatThrownBy(()->login.complete(ref,id(),"demo-seller-1")).hasMessageContaining("回调状态无效");
        login.complete(ref,nonce,"demo-seller-1");
        assertThat(status()).isEqualTo("AUTHORIZED");
        assertThatThrownBy(()->login.complete(ref,nonce,"demo-seller-1")).hasMessageContaining("失效");
        verify(api,times(1)).authorize(account,"US");
        String connection=(String)s.one("select * from platform_connection where tenant=?",tenant).get("id");
        assertThat(s.scoped(tenant,()->sync.connection("us",connection))).containsEntry("scheduled",false);
        assertThat(s.scoped(tenant,()->login.status("us",tenant,session)).toString())
                .doesNotContain("nonce_hash","session_hash","request_key",ref.run(),nonce,"demo-seller-1");
        open();
        s.scoped(tenant,()->{sync.disable("us",connection,tenant);return null;});
        assertThat(status()).isEqualTo("STOPPED");
        handBack();
        login.complete(ref,nonce,"demo-seller-1");
        assertThat(s.scoped(tenant,()->sync.connection("us",connection))).containsEntry("enabled",false);
    }
    @Test void loginFailuresAreActionableAndReleaseTheSlotWithoutLoggingPrivateDetails() {
        for (var event:List.of("denied","invalid","unsupported","unavailable","configuration","restricted","throttled")) {
            open();
            assertThatThrownBy(()->login.desktop(ref,event)).hasMessageContaining("事件不匹配");
            action("takeover");
            String ticket=(String)action("ticket").get("ticket");
            if (event.equals("unavailable")) action("pause");
            login.desktop(ref,event);
            assertThat(status()).isEqualTo("PAUSED");
            assertThatThrownBy(()->login.ticket(ref,ticket,session,true)).hasMessageContaining("已失效");
            assertThatThrownBy(()->login.desktop(ref,"ready")).hasMessageContaining("已失效");
            String reason=switch (event) {
                case "denied" -> "取消授权";
                case "unsupported" -> "未授权的登录地址";
                case "unavailable" -> "授权服务暂时不可用";
                case "restricted" -> "站点访问受限";
                case "throttled" -> "过于频繁";
                case "configuration" -> "授权范围";
                default -> "回调校验失败";
            };
            assertThat(s.db.queryForObject("select message from seller_login where tenant=? and id=?",String.class,tenant,job))
                    .contains(reason).doesNotContain(nonce,session);
        }
        open();
        s.db.update("update seller_login set deadline=timestampadd(second,55,current_timestamp(6)) where tenant=? and id=?",tenant,job);
        var view=s.json.valueToTree(s.scoped(tenant,()->login.status("us",tenant,session)));
        assertThat(view.at("/jobs/0/remaining").asInt()).isBetween(1,55);
        s.db.update("update seller_login set deadline=current_timestamp(6) where tenant=? and id=?",tenant,job);
        login.reap();
        assertThat(status()).isEqualTo("STOPPED");
        assertThat(s.db.queryForObject("select message from seller_login where tenant=? and id=?",String.class,tenant,job))
                .contains("登录时限");
        assertThat(s.db.queryForList("select * from platform_connection where tenant=?",tenant)).isEmpty();
    }
    @Test void mismatchedAccountOrShopFailsClosedAndAllowsNewLogin() {
        handBack();
        login.complete(ref,nonce,"demo-other");
        assertThat(status()).isEqualTo("PAUSED");
        assertThat(s.db.queryForObject("select message from seller_login where tenant=? and id=?",String.class,tenant,job))
                .contains("卖家身份").doesNotContain("demo-other");
        verify(api,never()).authorize(account,"US");
        handBack();
        when(api.authorize(account,"US")).thenThrow(new TikTokShop.Failure("private response",false,0));
        login.complete(ref,nonce,"demo-seller-1");
        assertThat(status()).isEqualTo("PAUSED");
        assertThat(s.one("select message from seller_login where tenant=? and id=?",tenant,job).toString()).contains("授权店铺").doesNotContain("private response");
        assertThat(s.db.queryForList("select * from platform_connection where tenant=?",tenant)).isEmpty();
    }
    @Test void revokeDuringExternalRequestCannotInstallGrant() {
        handBack();
        when(api.authorize(account,"US")).thenAnswer(invocation->{
            s.db.update("update membership set active=false where tenant=?",tenant);
            return "cipher";
        });
        assertThatThrownBy(()->login.complete(ref,nonce,"demo-seller-1")).hasMessageContaining("失效");
        login.reap();
        assertThat(status()).isEqualTo("STOPPED");
        assertThat(s.db.queryForList("select * from platform_connection where tenant=?",tenant)).isEmpty();
    }
    @Test void siteChangeHeartbeatLossAndTimeoutReleaseExclusiveSlot() {
        open();
        action("takeover");
        s.db.update("update shop set market='UK' where tenant=?",tenant);
        assertThatThrownBy(()->login.desktop(ref,"ready")).hasMessageContaining("失效");
        login.reap();
        assertThat(status()).isEqualTo("STOPPED");
        s.db.update("update shop set market='US' where tenant=?",tenant);
        for (String field:List.of("heartbeat","deadline")) {
            open();
            s.db.update("update seller_login set "+field+"=? where tenant=?",java.sql.Timestamp.from(Instant.now().minusSeconds(1)),tenant);
            login.reap();
            assertThat(status()).isEqualTo("STOPPED");
        }
    }
    @Test void liveGrantRequiresExpectedSellerIsEncryptedAndExpires(@TempDir Path dir) throws Exception {
        var auth=new SellerOAuth(s,dir.toString());
        var settings=Map.of("appKey","key","appSecret","secret","shopId","12345","market","US","openId","expected",
                "serviceId","42","redirectUri","https://merchant.example/callback","encryptionKey",Base64.getEncoder().encodeToString(new byte[32]));
        var file=Files.createDirectory(dir.resolve(tenant)).resolve("us.login.json");
        Files.writeString(file,s.encode(settings));
        var profile=auth.live(tenant,"us","US");
        assertThat(profile.start("test")).isEqualTo("https://services.us.tiktokshop.com/open/authorize?service_id=42&state=test");
        assertThatThrownBy(()->auth.live(tenant,"us","GB")).hasMessageContaining("配置无效");
        var service=new SellerLogin(s,api,auth,null);
        var jp=new HashMap<>(settings);
        jp.put("market","JP");
        Files.writeString(file,s.encode(jp));
        assertThat(auth.live(tenant,"us","JP").start("test"))
                .isEqualTo("https://services.tiktokshop.com/open/authorize?service_id=42&state=test");
        var invalid=s.scoped(tenant,()->service.status("us",tenant,session));
        assertThat(invalid.get("modes")).isEqualTo(List.of("DEMO"));
        assertThat(invalid.get("liveIssue").toString()).contains("站点").doesNotContain("secret","expected","merchant.example");
        Files.writeString(file,s.encode(settings));
        var restored=s.scoped(tenant,()->service.status("us",tenant,session));
        assertThat(restored.get("liveIssue")).isEqualTo("");
        assertThat(restored.get("modes")).isEqualTo(List.of("DEMO","LIVE"));
        var data=s.json.createObjectNode().put("user_type",0).put("open_id","expected").put("access_token","private-token")
                .put("access_token_expire_in",Instant.now().plusSeconds(7200).getEpochSecond());
        var reply=s.json.createObjectNode().put("code",0);
        reply.set("data",data);
        var grant=auth.parse(profile,reply);
        assertThatThrownBy(()->auth.parse(profile,reply.deepCopy().put("code",false))).hasMessageContaining("身份");
        for (var malformed:List.of(data.deepCopy().put("user_type",0.5),data.deepCopy().put("user_type",false),
                data.deepCopy().put("access_token",123),data.deepCopy().put("access_token","secret\r\n"),
                data.deepCopy().put("access_token_expire_in",Long.MAX_VALUE))) {
            var bad=reply.deepCopy();
            bad.set("data",malformed);
            assertThatThrownBy(()->auth.parse(profile,bad)).hasMessageContaining("身份");
        }
        var expiring=new SellerOAuth.Grant(grant.account(),Instant.now().plusSeconds(10));
        assertThatThrownBy(()->auth.save(profile,expiring)).hasMessageContaining("过期");
        assertThat(s.db.queryForList("select * from seller_grant where tenant=?",tenant)).isEmpty();
        auth.save(profile,grant);
        assertThat(auth.account(tenant,"us","US").token()).isEqualTo("private-token");
        java.util.function.Supplier<Integer> shown=()->s.scoped(tenant,()->s.json.valueToTree(service.status("us",tenant,session)).get("grants").size());
        assertThat(shown.get()).isEqualTo(1);
        assertThat(s.one("select * from seller_grant where tenant=?",tenant).toString()).doesNotContain("private-token","secret");
        data.put("open_id","other");
        assertThatThrownBy(()->auth.parse(profile,reply)).hasMessageContaining("身份");
        data.put("open_id","expected").put("user_type",1);
        assertThatThrownBy(()->auth.parse(profile,reply)).hasMessageContaining("身份");
        s.db.update("update seller_grant set expires_at=current_timestamp where tenant=?",tenant);
        assertThatThrownBy(()->auth.account(tenant,"us","US")).hasMessageContaining("重新登录");
        auth.save(profile,grant);
        Files.writeString(file,s.encode(settings).replace("expected","other"));
        assertThat(shown.get()).isZero();
        assertThatThrownBy(()->auth.account(tenant,"us","US")).hasMessageContaining("重新登录");
    }
}
