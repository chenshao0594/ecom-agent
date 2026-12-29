package cn.ecom.pilot;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.util.*;

import static cn.ecom.pilot.AuthResult.success;
import static cn.ecom.pilot.Store.*;
import static cn.ecom.pilot.PermissionService.*;

/** mes-ai system/permission contract. Role menus are explicit, never cascade from a parent. */
@RestController
@RequestMapping("/admin-api/system/permission")
class PermissionController {
    private final Iam iam;
    private final Store s;
    PermissionController(Iam iam) { this.iam=iam; this.s=iam.s; }
    record RoleMenu(long roleId,@NotNull Set<@Positive @NotNull Long> menuIds) {}
    record UserRole(long userId,@NotNull Set<@Positive @NotNull Long> roleIds,Set<@Positive @NotNull Long> expectedRoleIds) {}
    record SaveScopes(long roleId,@NotNull List<@NotNull DocScope> scopes) {}

    @GetMapping("/list-role-menus")
    @PreAuthorize("@ss.hasPermission('system:permission:assign-role-menu')")
    AuthResult roleMenus(@RequestParam long roleId) {
        var ids=iam.roleMenus(roleId);
        ids.retainAll(iam.access().menuIds());
        return success(ids);
    }
    @PostMapping("/assign-role-menu")
    @PreAuthorize("@ss.hasPermission('system:permission:assign-role-menu')")
    AuthResult roleMenus(@Valid @RequestBody RoleMenu req) {
        return iam.change("roles/"+req.roleId,"分配菜单与按钮 "+req.menuIds,()->{
            iam.editable(req.roleId);
            if (!iam.access().menuIds().containsAll(req.menuIds)) throw Iam.forbidden();
            s.db.update("delete from system_role_menu where tenant_id=? and role_id=?",iam.tenant(),req.roleId);
            for (long id:req.menuIds)
                s.db.update("insert into system_role_menu(tenant_id,role_id,menu_id) values(?,?,?)",iam.tenant(),req.roleId,id);
            return true;
        });
    }
    @GetMapping("/list-user-roles")
    @PreAuthorize("@ss.hasPermission('system:permission:assign-user-role')")
    AuthResult userRoles(@RequestParam long userId,@RequestParam(defaultValue="false") boolean includeOptions) {
        s.one("select id from system_users where tenant_id=? and id=? and not deleted",iam.tenant(),userId);
        if (includeOptions) return success(s.db.queryForList("""
            select r.id,r.name,r.code,r.status,case when u.user_id is null then 0 else 1 end assigned
            from system_role r left join system_user_role u
              on u.tenant_id=r.tenant_id and u.role_id=r.id and u.user_id=?
            where r.tenant_id=? and (r.status=0 or u.user_id is not null)
            order by r.sort,r.id""",userId,iam.tenant()));
        return success(iam.userRoles(userId));
    }
    @PostMapping("/assign-user-role")
    @PreAuthorize("@ss.hasPermission('system:permission:assign-user-role')")
    AuthResult userRoles(@Valid @RequestBody UserRole req) {
        return iam.change("users/"+req.userId,"分配角色 "+req.roleIds,()->{
            if (req.expectedRoleIds!=null && !req.expectedRoleIds.equals(iam.userRoles(req.userId)))
                throw Store.conflict("用户角色已被其他管理员修改，请关闭窗口重新加载");
            iam.assign(req.userId,req.roleIds);
            return true;
        });
    }
    @GetMapping("/resources")
    @PreAuthorize("@ss.hasPermission('system:permission:assign-user-role')")
    AuthResult resources() { return success(RESOURCES); }
    @GetMapping("/doc-scopes")
    @PreAuthorize("@ss.hasPermission('system:permission:assign-user-role')")
    AuthResult scopes(@RequestParam long roleId) {
        iam.role(roleId);
        return success(iam.scopes(roleId));
    }
    @PutMapping("/doc-scopes")
    @PreAuthorize("@ss.hasPermission('system:permission:assign-user-role')")
    AuthResult scopes(@Valid @RequestBody SaveScopes req) {
        return iam.change("roles/"+req.roleId,"调整单据数据范围",()->{
            iam.editable(req.roleId);
            var pending=new LinkedHashMap<String,Integer>();
            for (var item:req.scopes) {
                var meta=RESOURCES.stream().filter(r->r.resourceCode().equals(item.resourceCode())).findFirst()
                        .orElseThrow(()->bad("未知单据类型"));
                var scope=DataScopeEnum.of(item.dataScope());
                if (!meta.scopes().contains(scope)) throw bad("单据不支持该范围");
                if (!iam.access().admin() && iam.access().identity().dataScopeType()!=1) throw Iam.forbidden();
                if (pending.put(item.resourceCode(),item.dataScope())!=null) throw bad("单据类型重复");
            }
            // Keep unchanged rows and log each change as in PermissionServiceImpl.saveDocScopes.
            for (var old:iam.scopes(req.roleId)) {
                Integer next=pending.remove(old.resourceCode());
                if (next==null)
                    s.db.update("delete from system_role_doc_permission where tenant_id=? and role_id=? and resource_code=?",
                            iam.tenant(),req.roleId,old.resourceCode());
                else if (next!=old.dataScope())
                    s.db.update("update system_role_doc_permission set data_scope=? where tenant_id=? and role_id=? and resource_code=?",
                            next,iam.tenant(),req.roleId,old.resourceCode());
                else continue;
                log(req.roleId,old.resourceCode(),old.dataScope(),next);
            }
            pending.forEach((code,scope)->{
                s.db.update("insert into system_role_doc_permission(tenant_id,role_id,resource_code,data_scope) values(?,?,?,?)",
                        iam.tenant(),req.roleId,code,scope);
                log(req.roleId,code,null,scope);
            });
            return true;
        });
    }
    private void log(long role,String code,Integer before,Integer after) {
        s.record(Objects.toString(iam.workspace(),""),iam.actor().username(),"roles/"+role+"/"+code,
                "单据权限 "+Objects.toString(before,"默认")+" → "+Objects.toString(after,"默认"));
    }
}
