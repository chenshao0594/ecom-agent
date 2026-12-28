package cn.ecom.pilot;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.util.*;

import static cn.ecom.pilot.AuthResult.success;
import static cn.ecom.pilot.Store.*;
import static cn.ecom.pilot.PermissionService.*;

@RestController
@RequestMapping("/admin-api/system/role")
class RoleController {
    private final Iam iam;
    private final Store s;
    RoleController(Iam iam) { this.iam=iam; this.s=iam.s; }
    record RoleForm(Long id,@NotBlank @Size(max=64) String name,
                    @NotNull @Pattern(regexp="[a-zA-Z][a-zA-Z0-9_-]{1,63}") String code,
                    int sort,int status,@Size(max=500) String remark) {}
    private List<Map<String,Object>> rows(String name,String code,Integer status) {
        return s.db.queryForList("""
            select id,name,code,sort,type,status,remark from system_role where tenant_id=? and name like ? and code like ?
            and status=coalesce(?,status) order by sort,id
            """,iam.tenant(),"%"+name+"%","%"+code+"%",status);
    }
    @GetMapping("/page")
    @PreAuthorize("@ss.hasPermission('system:role:query')")
    AuthResult page(@RequestParam(defaultValue="") String name,@RequestParam(defaultValue="") String code,
                    @RequestParam(required=false) Integer status,@RequestParam(defaultValue="1") int pageNo,
                    @RequestParam(defaultValue="20") int pageSize) {
        return Iam.page(rows(name,code,status),pageNo,pageSize);
    }
    @GetMapping({"/simple-list","/list-all-simple"})
    @PreAuthorize("@ss.hasAnyPermissions('system:user:query','system:role:query','system:permission:assign-user-role')")
    AuthResult simple() { return success(rows("","",0)); }
    @GetMapping("/get")
    @PreAuthorize("@ss.hasPermission('system:role:query')")
    AuthResult get(@RequestParam long id) { return success(iam.role(id)); }

    @PostMapping("/create")
    @PreAuthorize("@ss.hasPermission('system:role:create')")
    AuthResult create(@Valid @RequestBody RoleForm form) { return save(form,true); }
    @PutMapping("/update")
    @PreAuthorize("@ss.hasPermission('system:role:update')")
    AuthResult update(@Valid @RequestBody RoleForm form) { return save(form,false); }

    private AuthResult save(RoleForm f,boolean create) {
        Iam.status(f.status);
        if (Set.of(SUPER_ADMIN,TENANT_ADMIN,"viewer","operator").contains(f.code.toLowerCase(Locale.ROOT))) throw bad("角色编码已保留");
        return iam.change("roles/"+f.code,create?"新建角色":"修改角色",()->{
            if (create) {
                s.db.update("insert into system_role(tenant_id,name,code,type,sort,status,remark) values(?,?,?,2,?,?,?)",
                        iam.tenant(),f.name.trim(),f.code,f.sort,f.status,f.remark);
                return s.one("select id from system_role where tenant_id=? and code=?",iam.tenant(),f.code).get("id");
            }
            if (f.id==null) throw bad("请选择角色");
            iam.editable(f.id);
            s.db.update("update system_role set name=?,code=?,sort=?,status=?,remark=? where tenant_id=? and id=?",
                    f.name.trim(),f.code,f.sort,f.status,f.remark,iam.tenant(),f.id);
            iam.assigned(f.id).forEach(iam::project);
            return true;
        });
    }
    @DeleteMapping("/delete")
    @PreAuthorize("@ss.hasPermission('system:role:delete')")
    AuthResult delete(@RequestParam long id) {
        return iam.change("roles/"+id,"删除角色及其授权",()->{
            iam.editable(id);
            var users=iam.assigned(id);
            s.db.update("delete from system_role where tenant_id=? and id=?",iam.tenant(),id);
            users.forEach(iam::project);
            return true;
        });
    }
    @GetMapping("/export-excel")
    @PreAuthorize("@ss.hasPermission('system:role:export')")
    org.springframework.http.ResponseEntity<byte[]> export() {
        return IamWorkbook.export("roles",List.of("name","code","type","sort","status","remark"),rows("","",null));
    }
}
