package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.security.Principal;
import java.util.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import static cn.ecom.pilot.Store.*;

@RestController
@RequestMapping("/api/platform/usage/{tenant}/research/industry")
@PreAuthorize("@ss.hasPermission('system:usage:configure') and @ss.hasPermission('system:usage:query')")
class IndustrySamples {
    private final Store s;
    private final Dispatch dispatch;
    IndustrySamples(Store s,Dispatch dispatch) { this.s=s;this.dispatch=dispatch; }
    record Input(@Size(max=200000) String csv,UUID previous) {}
    @GetMapping Object read(@PathVariable String tenant,@RequestParam(required=false) UUID id) {
        var list=s.db.queryForList("""
            select id,digest,actor,checked_at from industry_sample where tenant=? order by checked_at desc limit 50""",tenant);
        if (list.isEmpty() && id==null) return Map.of("history",list);
        Object selected=id==null?list.getFirst().get("id"):id.toString();
        var row=s.one("select result from industry_sample where tenant=? and id=?",tenant,selected);
        return Map.of("history",list,"id",selected,"report",s.decode(row.get("result"),new TypeReference<JsonNode>(){}));
    }
    @PostMapping Object evaluate(@PathVariable String tenant,@RequestBody @Valid Input input,Principal user) {
        s.one("select id from workspace where id=?",tenant);
        if ((input.csv==null)==(input.previous==null)) throw bad("请提供样本或选择历史记录");
        String csv=input.csv==null?(String)s.one("select source_csv from industry_sample where tenant=? and id=?",
                tenant,input.previous.toString()).get("source_csv"):input.csv;
        if (csv.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>200000) throw bad("行业标注集不能超过 200 KB");
        var result=dispatch.industry(csv);
        String digest=TikTokShop.digest(csv),encoded=s.encode(result);
        return s.scoped(tenant,()->{
            s.lockWorkspace(tenant);
            var past=s.db.queryForList("""
                select id,result from industry_sample where tenant=? and digest=? order by checked_at desc limit 1""",tenant,digest);
            if (!past.isEmpty() && encoded.equals(past.getFirst().get("result"))) return Map.of("id",past.getFirst().get("id"));
            String id=id();
            s.db.update("insert into industry_sample(tenant,id,actor,digest,source_csv,result) values(?,?,?,?,?,?)",
                    tenant,id,user.getName(),digest,csv,encoded);
            s.record(tenant,user.getName(),id,"企业行业样本离线回归 "+digest);
            return Map.of("id",id);
        });
    }
}
