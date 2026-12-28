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
import java.util.List;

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
        tenants.createUser(id,name,encoder.encode(password),false,role);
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
        tenants.createUser(TenantService.PLATFORM,user,encoder.encode("initial-password"),false,"PLATFORM");
        var session=login(TenantService.PLATFORM,user,"initial-password",1,0);
        result(put(ROOT+"/user/profile/update-password").header("Authorization",bearer(session)).contentType(MediaType.APPLICATION_JSON)
                .content(s.encode(Map.of("oldPassword","initial-password","newPassword","changed-password"))),0);
        revoked(session);
        var updated=login(TenantService.PLATFORM,user,"changed-password",1,0);
        assertEquals("super_admin",result(info(updated),0).at("/roles/0").asText());
        assertEquals(1,s.db.queryForObject("select count(*) from access_log where tenant='' and actor=?",Integer.class,user));
    }

    MockHttpServletRequestBuilder request(JsonNode pair,MockHttpServletRequestBuilder req,Object body) {
        return req.header("Authorization",bearer(pair)).contentType(MediaType.APPLICATION_JSON).content(s.encode(body));
    }
    long createRole(JsonNode admin,String code) throws Exception {
        return result(request(admin,post(ROOT+"/role/create"),Map.of("name",code,"code",code,"sort",1,"status",0)),0).asLong();
    }
    void menu(JsonNode admin,long role,long...ids) throws Exception {
        result(request(admin,post(ROOT+"/permission/assign-role-menu"),Map.of("roleId",role,"menuIds",ids)),0);
    }
    void scope(JsonNode admin,long role,String resource,int type) throws Exception {
        result(request(admin,put(ROOT+"/permission/doc-scopes"),Map.of("roleId",role,
                "scopes",List.of(Map.of("resourceCode",resource,"dataScope",type)))),0);
    }
    long dept(JsonNode admin,String name,long parent,int type) throws Exception {
        return result(request(admin,post(ROOT+"/dept/create"),Map.of("name",name,"parentId",parent,"dataScopeType",type)),0).asLong();
    }
    long createManagedUser(JsonNode admin,String login,long dept,long...roles) throws Exception {
        return result(request(admin,post(ROOT+"/user/create"),Map.of("username",login,"nickname",login,
                "password","first-password","deptId",dept,"roleIds",roles,"shopIds",List.of("us"))),0).asLong();
    }
    String addShop(long company) {
        String key=tenants.getTenant(company).workspace();
        s.db.update("insert into shop(tenant,id,name,market,source_key) values(?,'us','美国','US','')",key);
        return key;
    }
    @Test void multiRolePagesAndButtonsChangeOnSameToken() throws Exception {
        long tenant=company("first-password");
        String key=addShop(tenant);
        var admin=login(tenant,"shared","first-password",1,0);
        long read=createRole(admin,"read"), write=createRole(admin,"write");
        menu(admin,read,20);
        menu(admin,write,21);
        long user=createManagedUser(admin,"agent",dept(admin,"电商",0,5),read,write);
        var agent=login(tenant,"agent","first-password",1,0);
        var grants=result(info(agent),0);
        assertEquals(2,grants.get("roles").size());
        assertEquals("tasks",grants.at("/menus/0/children/0/component").asText());
        assertEquals(1,grants.at("/menus/0/children").size());
        assertTrue(grants.get("permissions").toString().contains("ecom:task:create"));
        var form=Map.of("goal","选品调研","requestId",Store.id(),"shop","us","wanted",1);
        String url="/api/w/"+key+"/tasks";
        mvc.perform(request(agent,post(url),form)).andExpect(status().isOk());
        menu(admin,read);
        var onlyButton=result(info(agent),0);
        assertTrue(onlyButton.get("menus").isEmpty());
        assertTrue(onlyButton.get("permissions").toString().contains("ecom:task:create"));
        result(request(admin,put(ROOT+"/role/update"),Map.of("id",write,"name","write","code","write","status",1)),0);
        mvc.perform(request(agent,post(url),form)).andExpect(status().isForbidden());
        mvc.perform(request(agent,post(ROOT+"/permission/assign-user-role"),Map.of("userId",user,"roleIds",List.of(read))))
                .andExpect(status().isForbidden());
        result(request(admin,delete(ROOT+"/role/delete").param("id",Long.toString(write)),Map.of()),0);
        assertEquals(1,result(info(agent),0).get("roles").size());
    }

    @Test void departmentDefaultAndPerResourceUnionApplyBeforeListAndDetail() throws Exception {
        long tenant=company("first-password");
        String key=addShop(tenant);
        var admin=login(tenant,"shared","first-password",1,0);
        long a=dept(admin,"销售",0,5),b=dept(admin,"一组",a,5),other=dept(admin,"仓储",0,5);
        long read=createRole(admin,"read"), otherRole=createRole(admin,"extended");
        menu(admin,read,20,30);
        createManagedUser(admin,"member",a,read,otherRole);
        createManagedUser(admin,"peer",a,read);
        createManagedUser(admin,"child",b,read);
        createManagedUser(admin,"store",other,read);
        for (String actor:List.of("member","peer","child","store")) {
            s.db.update("""
                insert into task(tenant,id,owner_login,request_id,goal,shop_id,market,wanted,use_page,manual_review,status,message,reserved)
                values(?,?,?,?,?,'us','US',1,false,false,'WAITING_INPUT','',0)
                """,key,actor,actor,Store.id(),actor);
        }
        var member=login(tenant,"member","first-password",1,0);
        String base="/api/w/"+key;
        var overview=get(base+"/overview").header("Authorization",bearer(member));
        assertEquals(1,s.json.readTree(mvc.perform(overview).andReturn().getResponse().getContentAsByteArray()).required("tasks").size());
        scope(admin,read,"task",3);
        scope(admin,otherRole,"product",1);
        assertEquals(2,s.json.readTree(mvc.perform(overview).andReturn().getResponse().getContentAsByteArray()).required("tasks").size());
        mvc.perform(get(base+"/tasks/child").header("Authorization",bearer(member))).andExpect(status().isNotFound());
        scope(admin,otherRole,"task",4);
        assertEquals(3,s.json.readTree(mvc.perform(overview).andReturn().getResponse().getContentAsByteArray()).required("tasks").size());
        mvc.perform(get(base+"/tasks/child").header("Authorization",bearer(member))).andExpect(status().isOk());
        mvc.perform(get(base+"/tasks/store").header("Authorization",bearer(member))).andExpect(status().isNotFound());
        scope(admin,otherRole,"task",1);
        assertEquals(4,s.json.readTree(mvc.perform(overview).andReturn().getResponse().getContentAsByteArray()).required("tasks").size());
        s.db.update("delete from member_shop where tenant=? and login='member'",key);
        assertEquals(0,s.json.readTree(mvc.perform(overview).andReturn().getResponse().getContentAsByteArray()).required("tasks").size());
        mvc.perform(get(base+"/tasks/store").header("Authorization",bearer(member))).andExpect(status().isNotFound());
    }

    @Test void grantValidationRejectsCrossTenantReservedAndInvalidScopesAtomically() throws Exception {
        long a=company("first-password"),b=company("second-password");
        var admin=login(a,"shared","first-password",1,0);
        var another=login(b,"shared","second-password",1,0);
        long role=createRole(admin,"custom"), foreign=createRole(another,"custom");
        var request=post(ROOT+"/permission/assign-role-menu");
        mvc.perform(request(admin,request,Map.of("roleId",foreign,"menuIds",List.of(20)))).andExpect(status().isNotFound());
        mvc.perform(request(admin,post(ROOT+"/permission/assign-role-menu"),Map.of("roleId",role,"menuIds",List.of(150))))
                .andExpect(status().isForbidden());
        mvc.perform(request(admin,post(ROOT+"/role/create"),Map.of("name","伪造","code","super_admin"))).andExpect(status().isBadRequest());
        mvc.perform(request(admin,post(ROOT+"/permission/assign-user-role"),Map.of("userId",admin.get("userId").asLong(),"roleIds",List.of(role))))
                .andExpect(status().isForbidden());
        scope(admin,role,"task",3);
        var item=Map.of("resourceCode","task","dataScope",1);
        for (var invalid:List.of(List.of(item,item),List.of(Map.of("resourceCode","unknown","dataScope",1)),
                List.of(Map.of("resourceCode","task","dataScope",2)))) {
            mvc.perform(request(admin,put(ROOT+"/permission/doc-scopes"),Map.of("roleId",role,"scopes",invalid)))
                    .andExpect(status().isBadRequest());
        }
        var scopes=result(get(ROOT+"/permission/doc-scopes").param("roleId",Long.toString(role)).header("Authorization",bearer(admin)),0);
        assertEquals(3,scopes.at("/0/dataScope").asInt());
    }

    @Test void userAndDepartmentLifecycleProtectsReferencesAndRevokesAccess() throws Exception {
        long org=company("first-password");
        addShop(org);
        var admin=login(org,"shared","first-password",1,0);
        long parent=dept(admin,"一部",0,3),child=dept(admin,"二部",parent,5);
        mvc.perform(request(admin,put(ROOT+"/dept/update"),Map.of("id",parent,"parentId",child,"name","一部","dataScopeType",3)))
                .andExpect(status().isBadRequest());
        long id=createManagedUser(admin,"agent",child);
        var member=login(org,"agent","first-password",1,0);
        assertTrue(result(info(member),0).get("permissions").isEmpty());
        mvc.perform(request(admin,delete(ROOT+"/dept/delete").param("id",""+child),Map.of())).andExpect(status().isConflict());
        result(request(admin,put(ROOT+"/user/update-status"),Map.of("id",id,"status",1)),0);
        revoked(member);
        login(org,"agent","first-password",1,AuthResult.DISABLED);
        result(request(admin,delete(ROOT+"/user/delete").param("id",""+id),Map.of()),0);
        login(org,"agent","first-password",1,AuthResult.INVALID);
        result(request(admin,delete(ROOT+"/dept/delete").param("id",""+child),Map.of()),0);
    }

    @Test void platformCatalogPrunesDisabledBranchesAndPreservesManagementAccess() throws Exception {
        String name="system-"+Store.id();
        tenants.createUser(TenantService.PLATFORM,name,encoder.encode("initial-password"),false,"PLATFORM");
        var root=login(TenantService.PLATFORM,name,"initial-password",1,0);
        long org=company("first-password");
        addShop(org);
        var admin=login(org,"shared","first-password",1,0);
        var dir=Map.of("type",1,"name","选品部门","portal","W");
        mvc.perform(request(admin,post(ROOT+"/menu/create"),dir)).andExpect(status().isForbidden());
        long parent=result(request(root,post(ROOT+"/menu/create"),dir),0).asLong();
        long page=result(request(root,post(ROOT+"/menu/create"),Map.of("type",2,"name","选品视图","parentId",parent,
                "path","picks","component","tasks","permission","ecom:task:query","capability","research")),0).asLong();
        long button=result(request(root,post(ROOT+"/menu/create"),Map.of("type",3,"name","核验","parentId",page,
                "permission","ecom:task:inspect")),0).asLong();
        long role=createRole(admin,"picks");
        menu(admin,role,page,button);
        createManagedUser(admin,"staff",dept(admin,"选品",0,5),role);
        var member=login(org,"staff","first-password",1,0);
        assertEquals("picks",result(info(member),0).at("/menus/0/children/0/path").asText());
        assertTrue(result(info(member),0).path("permissions").toString().contains("ecom:task:inspect"));
        result(request(root,put(ROOT+"/menu/update"),Map.of("type",1,"name","选品部门","portal","W","id",parent,"status",1)),0);
        assertTrue(result(info(member),0).get("permissions").isEmpty());
        mvc.perform(request(root,put(ROOT+"/menu/update"),Map.of("type",1,"id",2,"name","系统管理","portal","A","status",1)))
                .andExpect(status().isBadRequest());
        for (long id:new long[]{button,page,parent})
            result(delete(ROOT+"/menu/delete").param("id",String.valueOf(id)).header("Authorization",bearer(root)),0);
        assertEquals(0,s.db.queryForObject("select count(*) from system_role_menu where role_id=?",Integer.class,role));
    }

    @Test void userWorkbookRoundTripHasNoImplicitGrantsOrPasswordInExport() throws Exception {
        long org=company("first-password");
        var admin=login(org,"shared","first-password",1,0);
        var template=List.of("username","nickname","password","deptId","mobile","email","remark");
        var workbook=IamWorkbook.export("users",template,List.of(Map.of(
                "username","staff","nickname","选品员","password","staff-password"))).getBody();
        var imported=result(multipart(ROOT+"/user/import").file("file",workbook).header("Authorization",bearer(admin)),0);
        assertEquals("staff",imported.at("/createUsernames/0").asText());
        var member=login(org,"staff","staff-password",1,0);
        assertTrue(result(info(member),0).get("permissions").isEmpty());
        mvc.perform(get(ROOT+"/user/export").header("Authorization",bearer(member))).andExpect(status().isForbidden());
        var response=mvc.perform(get(ROOT+"/user/export").header("Authorization",bearer(admin))).andExpect(status().isOk());
        String rows=WorkbookInput.csv(response.andReturn().getResponse().getContentAsByteArray());
        assertTrue(rows.contains("选品员"));
        assertFalse(rows.contains("password"));
    }

    @Test void migrationKeepsDisabledAccountAndSameNameInOtherTenantIndependent() throws Exception {
        long first=company("first-password"), second=company("second-password");
        s.db.update("update membership set active=false where tenant=? and login='shared'",tenants.getTenant(first).workspace());
        var script=new org.springframework.core.io.ClassPathResource("db/migration/V29__preserve_disabled_members.sql");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(script).execute(s.db.getDataSource());
        assertEquals(1,s.db.queryForObject("select status from system_users where tenant_id=? and username='shared'",Integer.class,first));
        assertEquals(0,s.db.queryForObject("select status from system_users where tenant_id=? and username='shared'",Integer.class,second));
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
