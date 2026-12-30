package cn.ecom.pilot;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;

/** The deployment, never the caller, binds one workspace to the dedicated seller desktop. */
@Component
final class DesktopRouting {
    static final String PRIVATE="seller-private", SHARED="seller-desktop";
    private final String workspace;
    private final String sharedUrl,dedicatedUrl;
    DesktopRouting(@Value("${SELLER_PRIVATE_WORKSPACE:}") String workspace,
                   @Value("${SELLER_DESKTOP_URL:http://seller-desktop:8102}") String shared,
                   @Value("${SELLER_PRIVATE_URL:http://seller-private:8102}") String dedicated) {
        if (!workspace.isEmpty() && (!workspace.matches("[a-zA-Z0-9_-]{1,64}") || shared.equals(dedicated)))
            throw new IllegalArgumentException("专用桌面必须指定有效企业编号和独立的服务地址");
        this.workspace=workspace;
        sharedUrl=shared;
        dedicatedUrl=dedicated;
    }
    boolean enabled() {return !workspace.isEmpty();}
    boolean dedicated(String tenant) {return enabled() && workspace.equalsIgnoreCase(tenant);}
    String url(String tenant) {return dedicated(tenant)?dedicatedUrl:sharedUrl;}
    String path(String tenant,String path) {
        return dedicated(tenant)?path.replace("/desktop/","/private-desktop/"):path;
    }
    String assigned() {return workspace;}
    boolean privateWorker(Principal worker) {
        if (PRIVATE.equals(worker.getName()) && enabled()) return true;
        if (SHARED.equals(worker.getName())) return false;
        throw forbidden();
    }
    void check(Principal worker,String tenant) {
        if (privateWorker(worker)!=dedicated(tenant)) throw forbidden();
    }
    private static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN,"该桌面无权处理此企业登录");
    }
}
