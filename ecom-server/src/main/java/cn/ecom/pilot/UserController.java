package cn.ecom.pilot;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.util.*;

import static cn.ecom.pilot.AuthResult.success;
import static cn.ecom.pilot.Store.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.http.ResponseEntity;
import org.springframework.web.multipart.MultipartFile;
import org.apache.commons.csv.*;
import java.io.*;
import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("/admin-api/system/user")
class UserController {
    private final Store s;
    private final Iam iam;
    private final TenantService tenants;
    private final BCryptPasswordEncoder encoder;
    private final Tenancy tenancy;
    private final AdminAuthService auth;
    private final jakarta.validation.Validator validator;
    UserController(Iam iam,TenantService tenants,BCryptPasswordEncoder encoder,Tenancy tenancy,
                   AdminAuthService auth,jakarta.validation.Validator validator) {
        this.auth=auth;
        this.tenancy=tenancy; this.validator=validator;
        this.s=iam.s; this.iam=iam; this.tenants=tenants; this.encoder=encoder;
    }
    record UserForm(Long id,@NotNull @Pattern(regexp="[A-Za-z0-9_-]{2,40}") String username,
                    @NotBlank @Size(max=64) String nickname,Long deptId,@Size(max=32) String mobile,
                    @Email @Size(max=128) String email,@Size(max=500) String remark,String password,
                    Integer status,Set<@NotNull @Positive Long> roleIds,Set<@NotBlank String> shopIds) {}
    record Status(long id,int status) {}
    private static final String SELECT="""
        select u.id,u.username,coalesce(u.nickname,u.username) as nickname,u.dept_id,d.name as dept_name,
            u.email,u.mobile,u.remark,u.status,u.last_login_time
        from system_users u left join system_dept d on d.tenant_id=u.tenant_id and d.id=u.dept_id
        where u.tenant_id=? and not u.deleted
        """;
    private Map<String,Object> view(Map<String,Object> row) {
        row.put("deptId",row.remove("dept_id"));
        row.put("deptName",row.remove("dept_name"));
        row.put("loginDate",row.remove("last_login_time"));
        return row;
    }
    private Map<String,Object> user(long id) { return view(s.one(SELECT+" and u.id=?",iam.tenant(),id)); }
    @GetMapping("/page")
    @PreAuthorize("@ss.hasPermission('system:user:query')")
    AuthResult page(@RequestParam(defaultValue="") String username,@RequestParam(defaultValue="") String nickname,
                    @RequestParam(required=false) Long deptId,@RequestParam(required=false) Integer status,
                    @RequestParam(defaultValue="1") int pageNo,@RequestParam(defaultValue="20") int pageSize) {
        if (pageNo<1 || pageSize<1 || pageSize>200) throw bad("无效分页");
        var args=new ArrayList<Object>(List.of(iam.tenant(),"%"+username+"%","%"+username+"%","%"+nickname+"%"));
        String where=" and (u.username like ? or u.nickname like ?) and coalesce(u.nickname,u.username) like ?";
        if (status!=null) { where+=" and u.status=?"; args.add(status); }
        if (deptId!=null) {
            var ids=new LinkedHashSet<Long>();
            ids.add(deptId);
            var children=s.db.queryForList("select id,parent_id from system_dept where tenant_id=?",iam.tenant());
            boolean added;
            do {
                added=false;
                for (var row:children) if (ids.contains(((Number)row.get("parent_id")).longValue()))
                    added |= ids.add(((Number)row.get("id")).longValue());
            } while (added);
            where+=" and u.dept_id in ("+String.join(",",Collections.nCopies(ids.size(),"?"))+")";
            args.addAll(ids);
        }
        var total=s.db.queryForObject("select count(*) from ("+SELECT+where+") q",Long.class,args.toArray());
        args.add(pageSize);args.add((long)(pageNo-1)*pageSize);
        var list=s.db.queryForList(SELECT+where+" order by u.id desc limit ? offset ?",args.toArray());
        var assigned=s.db.queryForList("""
            select ur.user_id,r.id,r.name from system_user_role ur join system_role r on r.id=ur.role_id and r.tenant_id=ur.tenant_id
            where ur.tenant_id=? order by r.sort,r.id
            """,iam.tenant()).stream().collect(java.util.stream.Collectors.groupingBy(r->r.get("user_id")));
        for (var row:list) {
            view(row);
            var roles=assigned.getOrDefault(row.get("id"),List.of());
            row.put("roleIds",roles.stream().map(r->r.get("id")).toList());
            row.put("roleNames",roles.stream().map(r->r.get("name")).toList());
        }
        return success(Map.of("list",list,"total",total));
    }
    @GetMapping("/get")
    @PreAuthorize("@ss.hasPermission('system:user:query')")
    AuthResult get(@RequestParam long id) {
        var data=user(id);
        data.put("roleIds",iam.userRoles(id));
        return success(data);
    }
    @GetMapping({"/list-all-simple","/simple-list"})
    @PreAuthorize("@ss.hasAnyPermissions('system:user:query','system:dept:query')")
    AuthResult simple() {
        return success(s.db.queryForList("select id,username,coalesce(nickname,username) as nickname from system_users where tenant_id=? and status=0 and not deleted",iam.tenant()));
    }
    @PostMapping("/create")
    @PreAuthorize("@ss.hasPermission('system:user:create')")
    AuthResult create(@Valid @RequestBody UserForm f) {
        return iam.change("users/"+f.username,"新增用户",()->save(f,true));
    }
    @PutMapping("/update")
    @PreAuthorize("@ss.hasPermission('system:user:update')")
    AuthResult update(@Valid @RequestBody UserForm f) {
        return iam.change("users/"+f.id,"修改用户",()->{save(f,false);return true;});
    }
    private long save(UserForm f,boolean create) {
        long org=iam.tenant();
        if (f.deptId!=null) {
            s.one("select id from system_dept where tenant_id=? and id=? and status=0",org,f.deptId);
            if (!iam.access().admin() && !Objects.equals(iam.access().identity().deptId(),f.deptId)) throw Iam.forbidden();
        }
        long id;
        if (create) {
            if (auth.demoAlias(iam.workspace(),f.username)) throw bad("演示入口已使用此账号别名");
            if (f.password==null || f.password.isBlank() || f.password.length()<10 || f.password.getBytes(StandardCharsets.UTF_8).length>72)
                throw bad("初始密码至少 10 位，最多 72 个 UTF-8 字节");
            if (f.status!=null) Iam.status(f.status);
            if (!iam.actor().platform() && !Integer.valueOf(1).equals(f.status)) tenancy.checkSeat(iam.workspace());
            tenants.createUser(org,f.username,encoder.encode(f.password),false,null);
            id=((Number)s.one("select id from system_users where tenant_id=? and username=?",org,f.username).get("id")).longValue();
            if (!iam.actor().platform()) s.db.update("insert into membership(tenant,login,role) values(?,?,'VIEWER')",iam.workspace(),f.username);
        } else {
            if (f.id==null || !f.username.equals(user(f.id).get("username"))) throw bad("账号不可更名");
            id=f.id;
            iam.checkTarget(id);
        }
        s.db.update("update system_users set nickname=?,dept_id=?,mobile=?,email=?,remark=? where tenant_id=? and id=?",
                f.nickname.trim(),f.deptId,f.mobile,f.email,f.remark,org,id);
        if (f.status!=null) status(id,f.status);
        if (f.roleIds!=null) {
            iam.require("system:permission:assign-user-role");
            iam.assign(id,f.roleIds);
        }
        if (f.shopIds!=null && !iam.actor().platform()) {
            iam.require("system:shop:assign");
            s.db.update("delete from member_shop where tenant=? and login=?",iam.workspace(),f.username);
            for (String shop:f.shopIds) {
                s.one("select id from shop where tenant=? and id=?",iam.workspace(),shop);
                if (!s.hasShop(iam.actor().username(),shop)) throw Iam.forbidden();
                s.db.update("insert into member_shop(tenant,login,shop_id) values(?,?,?)",iam.workspace(),f.username,shop);
            }
        }
        return id;
    }
    private void status(long id,int status) {
        Iam.status(status);
        var row=user(id);
        if (!iam.actor().platform()) {
            if (status==0 && ((Number)row.get("status")).intValue()!=0) tenancy.checkSeat(iam.workspace());
            s.db.update("update membership set active=? where tenant=? and login=?",status==0,iam.workspace(),row.get("username"));
        }
        s.db.update("update system_users set status=? where tenant_id=? and id=?",status,iam.tenant(),id);
        if (status!=0) iam.tokens.revokeUser(iam.tenant(),id);
    }
    @PutMapping("/update-status")
    @PreAuthorize("@ss.hasPermission('system:user:update')")
    AuthResult status(@RequestBody Status f) {
        return iam.change("users/"+f.id,f.status==0?"启用账号":"停用账号",()->{
            iam.checkTarget(f.id);status(f.id,f.status);return true;
        });
    }
    @DeleteMapping("/delete")
    @PreAuthorize("@ss.hasPermission('system:user:delete')")
    AuthResult delete(@RequestParam long id) {
        return iam.change("users/"+id,"删除账号并保留历史归属",()->{
            iam.checkTarget(id);
            status(id,1);
            s.db.update("delete from system_user_role where tenant_id=? and user_id=?",iam.tenant(),id);
            s.db.update("update system_users set deleted=true,dept_id=null,password_hash='disabled' where tenant_id=? and id=?",iam.tenant(),id);
            return true;
        });
    }
    private static final List<String> TEMPLATE=List.of("username","nickname","password","deptId","mobile","email","remark");
    @GetMapping("/get-import-template")
    @PreAuthorize("@ss.hasPermission('system:user:import')")
    ResponseEntity<byte[]> template() { return IamWorkbook.export("user-template",TEMPLATE,List.of()); }
    @GetMapping("/export")
    @PreAuthorize("@ss.hasPermission('system:user:export')")
    ResponseEntity<byte[]> export() {
        return IamWorkbook.export("users",List.of("username","nickname","dept_name","mobile","email","status","remark"),
                s.db.queryForList(SELECT+" order by u.id",iam.tenant()));
    }
    @PostMapping("/import")
    @PreAuthorize("@ss.hasPermission('system:user:import')")
    AuthResult upload(@RequestParam MultipartFile file) {
        if (file.isEmpty() || file.getSize()>1048576) throw bad("请上传不超过 1 MB 的 XLSX 文件");
        return iam.change("users/import","批量导入账号",()->{
            try (var parser=CSVFormat.RFC4180.builder().setHeader().setSkipHeaderRecord(true).build()
                    .parse(new StringReader(WorkbookInput.csv(file.getBytes())))) {
                if (!parser.getHeaderNames().equals(TEMPLATE)) throw bad("请使用用户导入模板");
                var names=new ArrayList<String>();
                for (var row:parser) {
                    var form=new UserForm(null,row.get(0).trim(),row.get(1).trim(),row.get(3).isBlank()?null:Long.valueOf(row.get(3)),
                            row.get(4),row.get(5),row.get(6),row.get(2),0,null,null);
                    if (!validator.validate(form).isEmpty()) throw bad("第 "+(row.getRecordNumber()+1)+" 行用户字段无效");
                    save(form,true);
                    names.add(form.username);
                }
                return Map.of("createUsernames",names);
            } catch (IOException | IllegalArgumentException e) { throw bad("请检查导入模板和部门编号"); }
        });
    }
}
