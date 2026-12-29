package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.*;
import java.math.BigDecimal;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static cn.ecom.pilot.Store.*;
import static cn.ecom.pilot.ActionGateway.field;

/** A project can be assigned to just one workspace. Provider totals never release individual reservations. */
@Component
class ProjectCosts {
    private final Store s;
    private final Path file;
    private final boolean demo;
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    ProjectCosts(Store s,@Value("${MODEL_BILLING_DIR:.local/billing}") String directory,
                 @Value("${ecom.demo-password:}") String sample) {
        this.s=s;file=Path.of(directory,"projects.json");demo=!sample.isBlank();
    }
    record Statement(String project,SortedMap<LocalDate,BigDecimal> days,BigDecimal amount,BigDecimal settled,
                     BigDecimal reserved,int pending,BigDecimal difference) {}
    static String project(JsonNode map,String tenant) {
        String id=field(map,tenant);
        int matches=0;
        for (var entry:map) if (id.equals(entry.asText())) matches++;
        if (!id.matches("proj_[A-Za-z0-9_-]{1,120}") || matches!=1) throw conflict("账单项目必须独占并绑定当前企业");
        return id;
    }
    static void append(JsonNode page,String project,YearMonth month,Map<LocalDate,BigDecimal> days) {
        if (!page.path("data").isArray() || !page.path("has_more").isBoolean()) throw conflict("费用分页不完整");
        for (var b:page.path("data")) {
            long from=b.path("start_time").asLong(-1);
            if (from<0 || from>253402214400L || from%86400!=0 || b.path("end_time").asLong(-1)!=from+86400 ||
                    !b.path("results").isArray()) throw conflict("供应商返回的账期无效");
            LocalDate day=LocalDate.ofEpochDay(from/86400);
            if (!month.equals(YearMonth.from(day)) || days.containsKey(day)) throw conflict("供应商账期重复或越界");
            BigDecimal value=BigDecimal.ZERO;
            for (var r:b.path("results")) {
                var a=r.path("amount");
                if (!project.equals(field(r,"project_id")) || !"usd".equalsIgnoreCase(field(a,"currency"))
                        || !a.path("value").isNumber()) throw conflict("项目或金额不匹配");
                value=value.add(a.path("value").decimalValue());
            }
            days.put(day,value);
        }
    }
    private String live(String tenant,YearMonth month,Map<LocalDate,BigDecimal> days) {
        if (!month.isBefore(YearMonth.now(ZoneOffset.UTC))) throw bad("正式费用仅可读取已结束的 UTC 月");
        if (!Files.isRegularFile(file)) throw conflict("未配置模型供应商账单项目");
        try {
            var config=s.json.readTree(Files.readString(file));
            String project=project(config.path("projects"),tenant),key=field(config,"adminKey");
            if (!key.matches("[!-~]{1,1024}")) throw conflict("账单配置无效");
            long from=month.atDay(1).toEpochDay()*86400;
            long to=month.plusMonths(1).atDay(1).toEpochDay()*86400;
            String url="https://api.openai.com/v1/organization/costs?bucket_width=1d&limit=31&group_by=project_id&project_ids="
                    +project+"&start_time="+from+"&end_time="+to;
            String next="";
            var seen=new HashSet<String>();
            do {
                var req=HttpRequest.newBuilder(URI.create(url+next)).header("Authorization","Bearer "+key)
                        .timeout(Duration.ofSeconds(12)).GET().build();
                var res=client.send(req,HttpResponse.BodyHandlers.ofInputStream());
                try (var body=res.body()) {
                    byte[] data=body.readNBytes(1048577);
                    if (res.statusCode()!=200 || data.length>1048576) throw conflict("费用读取失败，请核对供应商项目、权限和限流");
                    var page=s.json.readTree(data);
                    append(page,project,month,days);
                    if (!page.get("has_more").asBoolean()) break;
                    String cursor=field(page,"next_page");
                    if (!seen.add(cursor) || seen.size()>30 || cursor.length()>2048) throw conflict("费用分页异常");
                    next="&page="+URLEncoder.encode(cursor, StandardCharsets.UTF_8);
                }
            } while (true);
            if (days.size()!=month.lengthOfMonth()) throw conflict("供应商未返回整月数据，未保存部分结果");
            return project;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();throw conflict("费用读取中断");
        } catch (IOException e) { throw conflict("无法读取费用，请检查账单配置与网络"); }
    }

    Statement fetch(String tenant,String engine,String month,List<ModelBills.Local> ledger) {
        var period=YearMonth.parse(month);
        if (ledger.size()>5000) throw bad("用量超过核对上限");
        var days=new TreeMap<LocalDate,BigDecimal>();
        String project;
        if ("REPLAY".equals(engine) && demo) {
            project="demo-"+tenant;
            days.put(period.atDay(1),new BigDecimal("0.0034"));
            days.put(period.atDay(2),new BigDecimal("0.0016"));
        } else if ("LIVE".equals(engine)) project=live(tenant,period,days);
        else throw conflict("未启用模拟计量");
        var total=days.values().stream().reduce(BigDecimal.ZERO,BigDecimal::add);
        BigDecimal settled=BigDecimal.ZERO,held=BigDecimal.ZERO;
        int count=0;
        for (var entry:ledger) {
            if ("SETTLED".equals(entry.state())) settled=settled.add(entry.usd());
            else { held=held.add(entry.usd());count++; }
        }
        return new Statement(project,days,total,settled,held,count,total.subtract(settled));
    }
}
