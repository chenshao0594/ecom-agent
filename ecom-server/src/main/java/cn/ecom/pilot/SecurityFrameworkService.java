package cn.ecom.pilot;

import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

/** Same @ss expression contract as mes-ai. Unknown permissions are denied. */
@Service("ss")
public class SecurityFrameworkService {
    private final PermissionService permissions;
    SecurityFrameworkService(PermissionService permissions) { this.permissions=permissions; }
    public boolean hasPermission(String permission) {
        var auth=SecurityContextHolder.getContext().getAuthentication();
        if (auth==null || !(auth.getPrincipal() instanceof LoginUser user)) return false;
        var access=permissions.access(user);
        return access!=null && access.identity().id()==user.id() && access.has(permission);
    }
    public boolean hasAnyPermissions(String... codes) {
        for (String code:codes) if (hasPermission(code)) return true;
        return false;
    }
}
