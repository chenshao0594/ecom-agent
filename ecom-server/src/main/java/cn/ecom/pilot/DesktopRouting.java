package cn.ecom.pilot;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;
import java.util.*;

/** Binding and credentials come from the deployment. Clients cannot choose a worker. */
@Component
final class DesktopRouting {
    static final String PRIVATE="seller-private", SHARED="seller-desktop";
    private final Map<String,String> workers=new LinkedHashMap<>();
    private final Map<String,String> keys=new HashMap<>();
    private final String sharedUrl,dedicatedUrl;

    DesktopRouting(@Value("${SELLER_PRIVATE_WORKSPACE:}") String workspace,
                   @Value("${SELLER_DESKTOP_URL:http://seller-desktop:8102}") String shared,
                   @Value("${SELLER_PRIVATE_URL:http://seller-private:8102}") String dedicated,
                   @Value("${SELLER_PRIVATE_KEY:}") String key,
                   @Value("${SELLER_DESKTOP_ROUTES:}") String routes) {
        sharedUrl=shared;
        dedicatedUrl=dedicated;
        if (!workspace.isEmpty()) bind(workspace,PRIVATE,key);
        if (!routes.isEmpty()) for (String entry:routes.split(",",-1)) {
            String[] parts=entry.split(":",-1);
            if (parts.length!=3 || !parts[0].matches("[0-9a-f]{16}")) throw invalid();
            bind(parts[1],PRIVATE+"-"+parts[0],parts[2]);
        }
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("专用桌面须配置唯一的企业编号、服务地址和至少 24 位的独立密钥");
    }
    private void bind(String tenant,String worker,String key) {
        if (!tenant.matches("[a-zA-Z0-9_-]{1,64}") || key.length()<24 || keys.containsValue(key)
                || keys.putIfAbsent(worker,key)!=null || workers.putIfAbsent(normal(tenant),worker)!=null
                || sharedUrl.equals(url(tenant))) throw invalid();
    }
    void validateKeys(String... others) {
        for (String secret:others) if (keys.containsValue(secret)) throw invalid();
    }
    String authenticate(String header) {
        for (var entry:keys.entrySet()) if (Security.same(header,"Bearer "+entry.getValue())) return entry.getKey();
        return null;
    }
    boolean seller(String principal) {return SHARED.equals(principal) || keys.containsKey(principal);}
    private static String normal(String tenant) {return tenant.toLowerCase(Locale.ROOT);}
    private String worker(String tenant) {return workers.getOrDefault(normal(tenant),SHARED);}
    boolean enabled() {return !workers.isEmpty();}
    boolean dedicated(String tenant) {return !SHARED.equals(worker(tenant));}
    String url(String tenant) {
        return switch (worker(tenant)) {
            case SHARED -> sharedUrl;
            case PRIVATE -> dedicatedUrl;
            default -> "http://"+worker(tenant)+":8102";
        };
    }
    String path(String tenant,String path) {
        String worker=worker(tenant);
        return switch (worker) {
            case SHARED -> path;
            case PRIVATE -> path.replace("/desktop/","/private-desktop/");
            default -> path.replace("/desktop/","/private-desktop-"+worker.substring(PRIVATE.length()+1)+"/");
        };
    }
    record Queue(boolean dedicated,List<String> tenants) {}
    Queue queue(Principal principal) {
        if (SHARED.equals(principal.getName())) return new Queue(false,List.copyOf(workers.keySet()));
        for (var entry:workers.entrySet()) if (entry.getValue().equals(principal.getName()))
            return new Queue(true,List.of(entry.getKey()));
        throw forbidden();
    }
    void check(Principal principal,String tenant) {
        if (!worker(tenant).equals(principal.getName())) throw forbidden();
    }
    private static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN,"该桌面无权处理此企业登录");
    }
}
