package cn.ecom.pilot;

import org.springframework.stereotype.Service;
import java.security.*;
import java.util.*;
import static cn.ecom.pilot.Store.*;

/** Read, transfer outside the tenant transaction, then recheck access and the exact version before switching. */
@Service
class MaterialArchive {
    static final int MAX_BYTES=4*1024*1024;
    private final Store s;
    private final OpsEndpoints gateway;
    MaterialArchive(Store s,OpsEndpoints gateway) {this.s=s;this.gateway=gateway;}
    boolean enabled() {return gateway.enabled("archive");}
    record File(String name,String digest,int version,String store,byte[] content) {}
    private File fetch(String tenant,String actor,String id,boolean edit,boolean content) {
        var grant=s.rbac.access(tenant,actor);
        if (grant==null || !grant.has("ecom:material:download") ||
                edit && (!grant.has("ecom:material:create") || !grant.has("ecom:material:query")))
            throw s.denied(tenant,actor,id,"资料权限已变更，请刷新");
        s.checkMaterial(actor,id);
        var row=s.one("select filename,digest,shop_id,kind,archive_store,archive_version"+(content?",raw_file":"")+
                " from material where tenant=? and id=?",tenant,id);
        var shop=(String)row.get("shop_id");
        var kind=(String)row.get("kind");
        s.checkShop(actor,shop);
        if (edit && !Boolean.TRUE.equals(s.one("select enabled from shop where tenant=? and id=?",tenant,shop).get("enabled")))
            throw conflict("店铺已停用");
        if (Set.of("PAYOUT_BOOK","BANK_BOOK").contains(kind) && !grant.has("ecom:sync:payout"))
            throw s.denied(tenant,actor,id,"缺少打款与到账核对权限");
        s.require(tenant,actor,Materials.BUSINESS.contains(kind)?"diagnosis":"research");
        return new File((String)row.get("filename"),(String)row.get("digest"),(int)row.get("archive_version"),
                (String)row.get("archive_store"),(byte[])row.get("raw_file"));
    }
    static void verify(byte[] body,String digest) {
        try {
            if (body==null || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)).equals(digest))
                throw conflict("原件摘要不一致，已阻止使用，请核对备份");
        } catch (NoSuchAlgorithmException e) {throw new IllegalStateException(e);}
    }
    File handle(String tenant,String actor,String id,String action,int expected) {
        boolean edit=!action.equals("download");
        var file=s.member(tenant,actor,id,edit,()->fetch(tenant,actor,id,edit,true));
        if (edit && expected!=file.version) throw conflict("原件版本已更新，请刷新资料");
        if ("archive".equals(action) && file.store!=null || "restore".equals(action) && file.store==null)
            throw conflict("原件位置已变化，请刷新资料");
        if (file.store==null) verify(file.content,file.digest);
        if (file.store==null && !edit) return file;
        if (file.store==null && !"archive".equals(action)) throw conflict("请先归档原件");
        var target=gateway.destination("archive");
        if (file.store!=null && !target.identity().equals(file.store)) throw conflict("原归档位置不可用，请检查存储配置");
        String key=TikTokShop.digest(tenant+"/"+id+"/"+file.digest);
        var bytes=gateway.original(target,key,file.content);
        verify(bytes,file.digest);
        return s.member(tenant,actor,id,edit,()->{
            var current=fetch(tenant,actor,id,edit,false);
            if (current.version!=file.version || !file.digest.equals(current.digest)
                    || !gateway.destination("archive").identity().equals(target.identity()))
                throw conflict("原件或归档配置已变化，请重试");
            if (edit) {
                boolean restore=action.equals("restore");
                if (s.db.update("""
                        update material set raw_file=?,archive_store=?,archive_pending=false,archive_version=archive_version+1,
                          verified_at=current_timestamp(6) where tenant=? and id=? and archive_version=?""",
                        restore?bytes:null,restore?null:target.identity(),tenant,id,expected)!=1)
                    throw conflict("原件版本已更新，请刷新资料");
                s.record(tenant,actor,id,restore?"校验并回迁资料原件":action.equals("archive")?"归档资料原件":"校验已归档原件");
            }
            return new File(file.name,file.digest,file.version,file.store,bytes);
        });
    }
}
