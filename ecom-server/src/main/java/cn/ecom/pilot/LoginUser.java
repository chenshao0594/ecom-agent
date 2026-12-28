package cn.ecom.pilot;

import java.security.Principal;

record LoginUser(long id,long tenantId,String workspace,String username,String role,int clientType,String sessionHash) implements Principal {
    @com.fasterxml.jackson.annotation.JsonIgnore @Override public String getName() { return username; }
    boolean platform() { return tenantId==TenantService.PLATFORM && workspace==null; }
    @Override public String toString() { return tenantId+"/"+id; }
}
