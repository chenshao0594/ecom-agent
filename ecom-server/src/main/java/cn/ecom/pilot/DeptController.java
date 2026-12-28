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
@RequestMapping("/admin-api/system/dept")
class DeptController {
    private final Iam iam;
    private final Store s;
    DeptController(Iam iam) { this.iam=iam; this.s=iam.s; }
    record Dept(Long id,long parentId,@NotBlank @Size(max=64) String name,int sort,int status,int dataScopeType) {}
    private List<Dept> rows() {
        return s.db.query("select * from system_dept where tenant_id=? order by sort,id",(rs,i)->
            new Dept(rs.getLong("id"),rs.getLong("parent_id"),rs.getString("name"),rs.getInt("sort"),
                    rs.getInt("status"),rs.getInt("data_scope_type")),iam.tenant());
    }
    @GetMapping("/list")
    @PreAuthorize("@ss.hasPermission('system:dept:query')")
    AuthResult list(@RequestParam(defaultValue="") String name,@RequestParam(required=false) Integer status) {
        return success(rows().stream().filter(d->d.name.contains(name) && (status==null || d.status==status)).toList());
    }
    @GetMapping({"/list-all-simple","/simple-list"})
    @PreAuthorize("@ss.hasAnyPermissions('system:dept:query','system:user:query','system:user:create','system:user:update')")
    AuthResult simple() { return success(rows().stream().filter(d->d.status==0).toList()); }
    @GetMapping("/get")
    @PreAuthorize("@ss.hasPermission('system:dept:query')")
    AuthResult get(@RequestParam long id) { return success(rows().stream().filter(d->d.id==id).findFirst().orElseThrow(()->bad("部门不存在"))); }
    @PostMapping("/create")
    @PreAuthorize("@ss.hasPermission('system:dept:create')")
    AuthResult create(@Valid @RequestBody Dept form) { return save(form,true); }
    @PutMapping("/update")
    @PreAuthorize("@ss.hasPermission('system:dept:update')")
    AuthResult update(@Valid @RequestBody Dept form) { return save(form,false); }
    private AuthResult save(Dept f,boolean create) {
        Iam.status(f.status);
        if (!Set.of(1,3,4,5).contains(f.dataScopeType)) throw bad("不支持的部门默认范围");
        if (!iam.access().admin() && iam.access().identity().dataScopeType()!=1 && f.dataScopeType!=5) throw Iam.forbidden();
        return iam.change("dept/"+f.name,(create?"创建":"修改")+"部门，数据范围 "+f.dataScopeType,()->{
            Map<Long,Dept> index=new HashMap<>();
            rows().forEach(d->index.put(d.id,d));
            if (!create && !index.containsKey(f.id)) throw bad("部门不存在");
            for (long parent=f.parentId;parent!=0;) {
                var node=index.get(parent);
                if (node==null || node.status!=0) throw bad("上级部门不存在或已停用");
                if (!create && parent==f.id) throw bad("不能将部门移入自身或下级");
                parent=node.parentId;
            }
            if (create) {
                s.db.update("insert into system_dept(tenant_id,parent_id,name,sort,status,data_scope_type) values(?,?,?,?,?,?)",
                        iam.tenant(),f.parentId,f.name.trim(),f.sort,f.status,f.dataScopeType);
                return s.one("select id from system_dept where tenant_id=? and parent_id=? and name=?",iam.tenant(),f.parentId,f.name.trim()).get("id");
            }
            if (f.status==1) checkEmpty(f.id);
            s.db.update("update system_dept set parent_id=?,name=?,sort=?,status=?,data_scope_type=? where tenant_id=? and id=?",
                    f.parentId,f.name.trim(),f.sort,f.status,f.dataScopeType,iam.tenant(),f.id);
            return true;
        });
    }
    private void checkEmpty(long id) {
        if (!s.db.queryForList("select id from system_dept where tenant_id=? and parent_id=?",iam.tenant(),id).isEmpty()
                || !s.db.queryForList("select id from system_users where tenant_id=? and dept_id=?",iam.tenant(),id).isEmpty())
            throw conflict("请先转移下级部门和成员");
    }
    @DeleteMapping("/delete")
    @PreAuthorize("@ss.hasPermission('system:dept:delete')")
    AuthResult delete(@RequestParam long id) {
        return iam.change("dept/"+id,"删除部门",()->{
            checkEmpty(id);
            if (s.db.update("delete from system_dept where tenant_id=? and id=?",iam.tenant(),id)!=1) throw bad("部门不存在");
            return true;
        });
    }
}
