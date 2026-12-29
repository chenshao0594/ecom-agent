package cn.ecom.pilot;

import java.security.Principal;

record LoginUser(long id,long tenantId,String workspace,String username,String role,int clientType,String sessionHash) implements Principal {
    @com.fasterxml.jackson.annotation.JsonIgnore @Override public String getName() { return username; }
    // Scope the HttpOnly proof to the same tenant/user/client tuple as the access token.
    static String desktopPath(long tenant,long user,int client) {
        return "/desktop/"+OAuth2TokenService.hash(tenant+"/"+user+"/"+client).substring(0,24);
    }
    String desktopPath() { return desktopPath(tenantId,id,clientType); }
    boolean platform() { return tenantId==TenantService.PLATFORM && workspace==null; }
    @Override public String toString() { return tenantId+"/"+id; }
}
