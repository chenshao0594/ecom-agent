package cn.ecom.pilot;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.util.*;

import static cn.ecom.pilot.AuthResult.success;
import static cn.ecom.pilot.Store.*;
import static cn.ecom.pilot.PermissionService.*;

/** The catalog belongs to the platform. Tenants grant only the enabled subset in their package. */
@RestController
@RequestMapping("/admin-api/system/menu")
class MenuController {
    private final Iam iam;
    private final Store s;
    MenuController(Iam iam) { this.iam=iam; this.s=iam.s; }
    record MenuSaveVO(Long id,long parentId,@NotBlank @Size(max=64) String name,@Min(1) @Max(3) int type,
                      int sort,@Size(max=160) String path,@Size(max=120) String component,@Size(max=100) String permission,
                      String portal,String capability,int status,Boolean visible,@Size(max=64) String icon,Boolean keepAlive) {}
    @GetMapping("/list")
    @PreAuthorize("@ss.hasPermission('system:menu:query')")
    AuthResult list(@RequestParam(defaultValue="") String name,@RequestParam(required=false) Integer status) {
        return success(iam.grants.menus().stream().filter(m->m.name().contains(name) && (status==null || status==m.status())).toList());
    }
    @GetMapping("/get")
    @PreAuthorize("@ss.hasPermission('system:menu:query')")
    AuthResult get(@RequestParam long id) {
        return success(iam.grants.menus().stream().filter(m->m.id()==id).findFirst().orElseThrow(()->bad("菜单不存在")));
    }
    @GetMapping({"/simple-list","/list-all-simple"})
    @PreAuthorize("@ss.hasAnyPermissions('system:permission:assign-role-menu','system:menu:query')")
    AuthResult simple() {
        var a=iam.access();
        return success(a.catalog().stream().filter(m->a.menuIds().contains(m.id())).toList());
    }
    @PostMapping("/create")
    @PreAuthorize("@ss.hasPermission('system:menu:create')")
    AuthResult create(@RequestBody @Valid MenuSaveVO form) { return save(form,true); }
    @PutMapping("/update")
    @PreAuthorize("@ss.hasPermission('system:menu:update')")
    AuthResult update(@RequestBody @Valid MenuSaveVO form) { return save(form,false); }
    private AuthResult save(MenuSaveVO f,boolean create) {
        if (!iam.actor().platform()) throw Iam.forbidden();
        Iam.status(f.status);
        return iam.change("menus/"+f.name,create?"创建菜单":"修改菜单",()->{
            var index=new LinkedHashMap<Long,Menu>();
            iam.grants.menus().forEach(m->index.put(m.id(),m));
            var old=create?null:index.get(f.id);
            if (!create && old==null) throw bad("菜单不存在");
            var parent=index.get(f.parentId);
            if (f.parentId!=0 && parent==null || f.type==3 && (parent==null || parent.type()!=2)
                    || f.type!=3 && parent!=null && parent.type()!=1) throw bad("页面挂在目录下，按钮挂在页面下");
            for (var node=parent;node!=null;node=index.get(node.parentId()))
                if (old!=null && node.id()==old.id()) throw bad("菜单不能指向自身或下级");
            String portal=Objects.toString(f.portal,parent==null?"W":parent.portal());
            String cap=Objects.toString(f.capability,parent==null?"":parent.capability());
            if (!Set.of("W","P","A").contains(portal) || parent!=null && !parent.portal().equals("A") && !portal.equals(parent.portal()))
                throw bad("菜单入口与上级不一致");
            if (!Set.of("","research","diagnosis","browser","execution","procurement").contains(cap)) throw bad("套餐能力无效");
            String path=f.type==3?"":Objects.toString(f.path,"").trim();
            String component=f.type==2?Objects.toString(f.component,"").trim():"";
            String permission=f.type==1?"":Objects.toString(f.permission,"").trim();
            if (f.type!=1 && !permission.matches("[a-zA-Z0-9_-]+(:[a-zA-Z0-9_-]+){2,}")) throw bad("权限标识格式应为 system:user:query");
            if (f.type==2 && (!path.matches("[A-Za-z0-9_-]+") || index.values().stream().noneMatch(m->
                    m.builtin() && m.type()==2 && m.component().equals(component) && m.permission().equals(permission)
                    && m.capability().equals(cap) && (m.portal().equals("A") || m.portal().equals(portal)))))
                throw bad("请选择已注册页面，并保持原权限与套餐范围");
            if (f.type==2 && index.values().stream().anyMatch(m->m!=old && path.equals(m.path()))) throw conflict("页面路径已使用");
            if (f.type==3 && index.values().stream().anyMatch(m->m!=old && permission.equals(m.permission()))) throw conflict("权限标识已使用");
            boolean visible=!Boolean.FALSE.equals(f.visible), keep=!Boolean.FALSE.equals(f.keepAlive);
            if (create) {
                s.db.update("""
                    insert into system_menu(parent_id,name,type,sort,path,component,permission,portal,capability,status,visible,icon,keep_alive)
                    values(?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,f.parentId,f.name.trim(),f.type,f.sort,path,component,permission,portal,cap,f.status,visible,f.icon,keep);
                return s.one("select id from system_menu where parent_id=? and name=?",f.parentId,f.name.trim()).get("id");
            }
            if (f.type!=old.type() || !portal.equals(old.portal())) throw bad("不能改变菜单类型或入口");
            if (old.builtin() && (!path.equals(old.path()) || !component.equals(old.component()) ||
                    !permission.equals(old.permission()) || !cap.equals(old.capability()) || f.parentId!=old.parentId()))
                throw bad("内置功能的路由、父级和授权标识不可变更");
            if ((old.id()==2 || old.id()==130 || old.permission().equals("system:menu:update")) &&
                    (f.status!=0 || !visible)) throw bad("保留菜单管理入口和编辑权限");
            s.db.update("""
                update system_menu set parent_id=?,name=?,sort=?,path=?,component=?,permission=?,capability=?,status=?,
                visible=?,icon=?,keep_alive=? where id=?
                """,f.parentId,f.name.trim(),f.sort,path,component,permission,cap,f.status,visible,f.icon,keep,f.id);
            return true;
        });
    }
    @DeleteMapping("/delete")
    @PreAuthorize("@ss.hasPermission('system:menu:delete')")
    AuthResult delete(@RequestParam long id) {
        if (!iam.actor().platform()) throw Iam.forbidden();
        return iam.change("menus/"+id,"删除菜单及其授权",()->{
            if (!s.db.queryForList("select id from system_menu where parent_id=?",id).isEmpty()) throw conflict("请先删除子菜单");
            if (s.db.update("delete from system_menu where id=? and default_grant is null",id)!=1) throw bad("内置菜单只能启停");
            return true;
        });
    }
}
