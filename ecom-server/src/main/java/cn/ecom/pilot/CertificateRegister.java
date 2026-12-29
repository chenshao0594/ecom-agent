package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;

/** Match platform attachments against a merchant's independent, verified register. */
final class CertificateRegister {
    static JsonNode fixture(ObjectMapper json,ActionGateway.Target t) {
        var ledger=json.createObjectNode().put("shopId",t.account()).put("market",t.market());
        var entry=ledger.putArray("records").addObject().put("productId",t.object()).put("category","5001")
                .put("certificateId","2").put("reference","DEMO-TEST-2").put("expiresAt",4102444800L)
                .put("state","7994".equals(t.object())?"REVOKED":"VALID");
        entry.putArray("attachments").add("files:demo-proof");
        return ledger;
    }

    static String verify(JsonNode ledger,ActionGateway.Target t,JsonNode product,String category,
                         Collection<String> issues,Instant now) {
        var certificates=product.path("certifications");
        if (certificates.isMissingNode() || certificates.isArray() && certificates.isEmpty()) return "无平台资质附件";
        if (!certificates.isArray() || !t.account().equals(ledger.path("shopId").asText())
                || !t.market().equals(ledger.path("market").asText()) || !ledger.path("records").isArray()) {
            issues.add("资质名册的店铺、地区或记录不符");
            return "名册不匹配";
        }
        var accepted=new TreeSet<String>();
        var seen=new HashSet<String>();
        for (var proof:certificates) {
            String id=proof.path("id").asText("");
            var matches=new ArrayList<JsonNode>();
            for (var record:ledger.path("records"))
                if (id.equals(record.path("certificateId").asText()) && t.object().equals(record.path("productId").asText())
                        && category.equals(record.path("category").asText())) matches.add(record);
            if (id.isBlank() || !seen.add(id) || matches.size()!=1) {
                issues.add("资质名册记录缺失或重复 "+id);
                continue;
            }
            var r=matches.getFirst();
            if (!"VALID".equals(r.path("state").asText())) {
                issues.add("资质已撤销或未核实 "+id);
                continue;
            }
            long expires=r.path("expiresAt").asLong(-1);
            if (expires<=now.getEpochSecond() || proof.hasNonNull("expiration_date") && proof.path("expiration_date").asLong()!=expires) {
                issues.add("名册有效期不符或已到期 "+id);
                continue;
            }
            var actual=new ArrayList<String>();
            for (String type:List.of("files","images")) {
                var list=proof.path(type);
                if (!list.isMissingNode() && !list.isArray()) issues.add("资质附件格式错误 "+id);
                for (var file:list) {
                    var value=file.path("id").asText(file.path("uri").asText(""));
                    if (value.isBlank()) issues.add("资质附件缺少编号 "+id);
                    actual.add(type+":"+value);
                }
            }
            var expected=new ArrayList<String>();
            if (r.path("attachments").isArray()) r.path("attachments").forEach(f->expected.add(f.asText()));
            Collections.sort(actual);Collections.sort(expected);
            String reference=r.path("reference").asText("");
            if (reference.isBlank() || reference.length()>100 || actual.isEmpty() || new HashSet<>(actual).size()!=actual.size()
                    || !actual.equals(expected)) issues.add("资质核验编号或附件与名册不符 "+id);
            else accepted.add(id+" / "+reference);
        }
        return accepted.isEmpty()?"无匹配凭据":"名册匹配 "+String.join("、",accepted);
    }
}
