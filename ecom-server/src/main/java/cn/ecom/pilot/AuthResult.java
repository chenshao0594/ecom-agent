package cn.ecom.pilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/** Same code/data/msg envelope as mes-ai CommonResult. */
record AuthResult(int code,Object data,String msg) {
    static final int INVALID=1_002_000_000, DISABLED=1_002_000_001, KICKED=1_002_000_010;
    static final int MISSING=1_002_015_000, INACTIVE=1_002_015_001, EXPIRED=1_002_015_002, UNKNOWN_NAME=1_002_015_007;
    static AuthResult success(Object data) { return new AuthResult(0,data,""); }
    static AuthResult failure(int code,String msg) { return new AuthResult(code,null,msg); }
    static AuthResult unavailable(TenantService.Tenant tenant) {
        if (tenant==null) return failure(MISSING,"租户不存在");
        return tenant.expired()?failure(EXPIRED,"企业已过期"):failure(INACTIVE,"企业已停用");
    }
    private static final ObjectMapper JSON=new ObjectMapper();
    static void error(HttpServletResponse response,int status,String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        JSON.writeValue(response.getOutputStream(),failure(status,message));
    }
}
