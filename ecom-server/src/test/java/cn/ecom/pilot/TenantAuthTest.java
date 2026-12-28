package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TenantAuthTest {
    static final String ROOT="/admin-api/system", INFO=ROOT+"/auth/get-permission-info";
    @Autowired MockMvc mvc;
    @Autowired Store s;
    @Autowired TenantService tenants;
    @Autowired BCryptPasswordEncoder encoder;

    long company(String password) {
        String key="org-"+Store.id().substring(0,10);
        s.db.update("insert into workspace(id,name) values(?,?)",key,key);
        tenants.save(key,"login-"+key,key+".example",true);
        long id=tenants.idFor(key);
        member(id,"shared",password,"ADMIN");
        return id;
    }
    void member(long id,String name,String password,String role) {
        tenants.createUser(id,name,encoder.encode(password),false);
        s.db.update("insert into membership(tenant,login,role) values(?,?,?)",tenants.getTenant(id).workspace(),name,role);
    }
    JsonNode result(MockHttpServletRequestBuilder request,int code) throws Exception {
        var raw=mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
        JsonNode response=s.json.readTree(raw.getContentAsByteArray());
        assertEquals(code,response.required("code").intValue(),response.path("msg").asText());
        assertNull(TenantContextHolder.getTenantId());
        assertNull(TenantContextHolder.workspace());
        return response.path("data");
    }
    JsonNode login(long id,String name,String password,int client,int code) throws Exception {
        return result(post(ROOT+"/auth/login").header("tenant-id",id).header("client-type",client)
                .contentType(MediaType.APPLICATION_JSON).content(s.encode(Map.of("username",name,"password",password))),code);
    }
    JsonNode refresh(long id,JsonNode pair,int client,int code) throws Exception {
        return result(post(ROOT+"/auth/refresh-token").header("tenant-id",id).header("client-type",client)
                .param("refreshToken",pair.required("refreshToken").asText()),code);
    }
    String bearer(JsonNode pair) { return "Bearer "+pair.required("accessToken").asText(); }
    MockHttpServletRequestBuilder info(JsonNode pair) { return get(INFO).header("Authorization",bearer(pair)); }
    void revoked(JsonNode pair) throws Exception { mvc.perform(info(pair)).andExpect(status().isUnauthorized()); }

    @Test void tenantDiscoveryAndRequestIsolation() throws Exception {
        long a=company("first-password"),b=company("second-password");
        var t=tenants.getTenant(a);
        assertEquals(a,result(get(ROOT+"/tenant/get-by-login-name").param("loginName"," "+t.loginName().toUpperCase()+" "),0).get("id").asLong());
        assertEquals(a,result(get(ROOT+"/tenant/get-by-website").param("website",t.workspace()+".EXAMPLE"),0).get("id").asLong());
        assertThrows(RuntimeException.class,()->tenants.save(t.workspace(),tenants.getTenant(b).loginName(),null,false));
        login(b,"shared","first-password",1,AuthResult.INVALID);
        var web=login(a,"shared","first-password",1,0);
        var user=result(info(web),0);
        assertEquals(a,user.at("/user/tenantId").asLong());
        assertEquals(t.workspace(),user.at("/workspace/id").asText());
        mvc.perform(info(web).header("tenant-id",b)).andExpect(status().isForbidden());
        mvc.perform(info(web).header("visit-tenant-id",b)).andExpect(status().isForbidden());
        mvc.perform(info(web).header("client-type",2)).andExpect(status().isForbidden());
        mvc.perform(info(web).header("tenant-id",a,b)).andExpect(status().isBadRequest());
        mvc.perform(get(INFO).cookie(new Cookie("ECOM_DESKTOP",web.get("accessToken").asText()))).andExpect(status().isUnauthorized());
        assertNull(TenantContextHolder.getTenantId());
        assertNull(TenantContextHolder.workspace());
    }

    @Test void sameClientEvictionRefreshAndLogoutAreScoped() throws Exception {
        long a=company("first-password"),b=company("second-password");
        var first=login(a,"shared","first-password",1,0);
        var app=login(a,"shared","first-password",2,0);
        var second=login(a,"shared","first-password",1,0);
        revoked(first);
        refresh(a,first,1,AuthResult.KICKED);
        refresh(b,second,1,AuthResult.KICKED);
        refresh(a,second,2,AuthResult.KICKED);
        var renewed=refresh(a,second,1,0);
        assertNotEquals(bearer(second),bearer(renewed));
        assertEquals(second.get("refreshToken"),renewed.get("refreshToken"));
        revoked(second);
        result(info(renewed),0);
        result(post(ROOT+"/auth/logout").header("Authorization",bearer(renewed)),0);
        revoked(renewed);
        refresh(a,renewed,1,AuthResult.KICKED);
        result(info(app),0);
    }

    @Test void expiredAccessRenewsOnlyWithinRefreshLifetime() throws Exception {
        long a=company("first-password");
        var web=login(a,"shared","first-password",1,0);
        s.db.update("update system_oauth2_session set expires_time=current_timestamp(6) where tenant_id=?",a);
        revoked(web);
        var renewed=refresh(a,web,1,0);
        result(info(renewed),0);
        s.db.update("update system_oauth2_session set expires_time=current_timestamp(6),refresh_expires_time=current_timestamp(6) where tenant_id=?",a);
        refresh(a,renewed,1,401);
        refresh(a,renewed,1,AuthResult.KICKED);
        revoked(renewed);
    }

    @Test void passwordManagementRevokesOnlyAffectedIdentity() throws Exception {
        long a=company("first-password"),b=company("second-password");
        var admin=login(a,"shared","first-password",1,0);
        var other=login(b,"shared","second-password",1,0);
        member(a,"reader","reader-password","VIEWER");
        var reader=login(a,"reader","reader-password",1,0);
        var phone=login(a,"reader","reader-password",2,0);
        for (var target:new JsonNode[]{other,reader}) {
            result(put(ROOT+"/user/update-password").header("Authorization",bearer(admin)).contentType(MediaType.APPLICATION_JSON)
                    .content(s.encode(Map.of("id",target.required("userId").asLong(),"password","reset-password"))),target==reader?0:404);
        }
        revoked(reader);
        revoked(phone);
        refresh(a,phone,2,AuthResult.KICKED);
        login(a,"reader","reader-password",1,AuthResult.INVALID);
        var updated=login(a,"reader","reset-password",1,0);
        result(put(ROOT+"/user/profile/update-password").header("Authorization",bearer(updated)).contentType(MediaType.APPLICATION_JSON)
                .content(s.encode(Map.of("oldPassword","reset-password","newPassword","reader-password-2"))),0);
        revoked(updated);
        result(info(login(a,"reader","reader-password-2",1,0)),0);
        result(info(other),0);
        var logs=result(get(ROOT+"/login-log/page").header("Authorization",bearer(admin)),0);
        assertTrue(logs.toString().contains("PASSWORD_RESET"));
        assertFalse(logs.toString().contains("reset-password"));
    }

    @Test void disabledAndExpiredTenantsCannotRefreshOrLogIn() throws Exception {
        long id=company("first-password");
        var user=login(id,"shared","first-password",1,0);
        String key=tenants.getTenant(id).workspace();
        s.db.update("update workspace set active=false where id=?",key);
        mvc.perform(info(user)).andExpect(status().isForbidden());
        refresh(id,user,1,AuthResult.INACTIVE);
        login(id,"shared","first-password",1,AuthResult.INACTIVE);
        s.db.update("update workspace set active=true,expires_at='2000-01-01 00:00:00' where id=?",key);
        refresh(id,user,1,AuthResult.EXPIRED);
        login(id,"shared","first-password",1,AuthResult.EXPIRED);
    }

    @Test void platformPasswordHasItsOwnAuditScope() throws Exception {
        String user="platform-"+Store.id();
        tenants.createUser(TenantService.PLATFORM,user,encoder.encode("initial-password"),false);
        var session=login(TenantService.PLATFORM,user,"initial-password",1,0);
        result(put(ROOT+"/user/profile/update-password").header("Authorization",bearer(session)).contentType(MediaType.APPLICATION_JSON)
                .content(s.encode(Map.of("oldPassword","initial-password","newPassword","changed-password"))),0);
        revoked(session);
        var updated=login(TenantService.PLATFORM,user,"changed-password",1,0);
        assertEquals("PLATFORM",result(info(updated),0).at("/roles/0").asText());
        assertEquals(1,s.db.queryForObject("select count(*) from access_log where tenant='' and actor=?",Integer.class,user));
    }

    @Test void nestedTenantWorkRestoresContextEvenOnFailure() {
        TenantUtils.execute(42L,"first",()->{
            assertThrows(RuntimeException.class,()->TenantUtils.execute(43L,"second",()->null));
            assertEquals(42,TenantContextHolder.getRequiredTenantId());
            assertEquals("first",TenantContextHolder.workspace());
            return null;
        });
        assertNull(TenantContextHolder.getTenantId());
        assertNull(TenantContextHolder.workspace());
    }
}
