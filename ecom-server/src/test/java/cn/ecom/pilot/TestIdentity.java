package cn.ecom.pilot;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import java.util.List;

/** Provision real tenant role mappings for service-layer fixtures. */
final class TestIdentity {
    static LoginUser create(Store s,String tenant,String name,String role) {
        TenantService tenants=new TenantService(s);
        if (s.db.queryForList("select id from system_tenant where workspace_id=?",tenant).isEmpty())
            tenants.save(tenant,tenant,null,true);
        long org=tenants.idFor(tenant);
        tenants.createUser(org,name,"unusable",false,role);
        long id=s.db.queryForObject("select id from system_users where tenant_id=? and username=?",Long.class,org,name);
        return new LoginUser(id,org,tenant,name,role,1,OAuth2TokenService.hash(Store.id()));
    }
    static void authenticate(LoginUser identity) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(identity,null,List.of()));
    }
}
