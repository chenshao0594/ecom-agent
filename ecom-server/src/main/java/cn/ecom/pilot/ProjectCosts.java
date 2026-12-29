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
    // Keep ownership when an operator edits the two mounted files or rolls back a policy.
    // The unique key also fences two concurrent first publications on different nodes.
    private boolean knownOwner(String tenant,String project) {
        var owners=s.db.queryForList("select tenant from model_project_owner where project_id=?",String.class,project);
        if (owners.isEmpty()) return false;
        if (!tenant.equals(owners.getFirst())) throw conflict("项目已有其他企业的历史绑定，不能重新分配");
        return true;
    }
    void claim(String tenant,String project) {
        if (knownOwner(tenant,project)) return;
        try {
            s.db.update("insert into model_project_owner(project_id,tenant) values(?,?)",project,tenant);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw conflict("项目绑定已发生变化，请刷新后核对");
        }
    }
    String binding(String tenant) {
        try {
            var config=s.json.readTree(Files.readString(file));
            if (config!=null) {
                var id=project(config.path("projects"),tenant);
                knownOwner(tenant,id);
                return id;
            }
        } catch (IOException e) { throw conflict("请配置企业独占的模型项目"); }
        throw conflict("模型项目配置无效");
    }
    void verifyPeriod(String tenant,String project,YearMonth month) {
        if (!knownOwner(tenant,project)) throw conflict("请先发布企业独占项目再读取供应商账单");
        if (s.db.queryForObject("""
            select count(*) from research_policy p where p.tenant=? and p.engine='LIVE'
            and (p.project_id is null or p.project_id<>?) and (
            exists(select 1 from research_run r where r.tenant=p.tenant and r.revision=p.revision and r.month_key=?)
            or exists(select 1 from model_trial t where t.tenant=p.tenant and t.revision=p.revision and t.month_key=?))""",
            Integer.class,tenant,project,month.toString(),month.toString())!=0)
            throw conflict("本月包含其他项目或未绑定的历史版本，请按请求核对");
    }
    void recheck(String tenant,String engine,String project,String month) {
        if (!"LIVE".equals(engine)) return;
        if (!binding(tenant).equals(project)) throw conflict("账单项目已变更，请重新读取");
        verifyPeriod(tenant,project,YearMonth.parse(month));
    }
    List<String> feeds() {
        if (!Files.isRegularFile(file)) return List.of();
        try {
            var tenants=s.json.readTree(Files.readString(file)).path("autoRequests");
            var names=new TreeSet<String>();
            if (tenants.isArray()) for (var v:tenants)
                if (v.isTextual() && v.asText().matches("[a-zA-Z0-9_-]{1,64}")) names.add(v.asText());
            return List.copyOf(names);
        } catch (IOException e) { throw conflict("请检查账单项目配置"); }
    }
    record Feed(String project,String digest,List<ModelBills.Entry> entries) {}
    Feed requests(String tenant,String engine,String month,boolean scheduled) {
        if (!month.matches("[0-9]{4}-(0[1-9]|1[0-2])")) throw bad("账期无效");
        String project,text;
        if ("REPLAY".equals(engine) && demo) {
            project="demo-"+tenant;
            text="project,month,reference,input,output,usd\n"+project+","+month+",demo-export,100,30,0.00016";
        } else if ("LIVE".equals(engine)) {
            project=binding(tenant);
            verifyPeriod(tenant,project,YearMonth.parse(month));
            var source=file.resolveSibling("requests").resolve(project).resolve(month+".csv");
            if (scheduled && Files.notExists(source)) return null;
            try (var in=Files.newInputStream(source,LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes=in.readNBytes(2000001);
                if (bytes.length>2000000) throw bad("请求账单不能超过 2 MB");
                text=new String(bytes,StandardCharsets.UTF_8);
            } catch(IOException e) { throw conflict("无法读取请求明细，请核对项目和账期文件"); }
        } else throw bad("来源未启用");
        return parse(text,project,month);
    }
    static Feed parse(String text,String project,String month) {
        var rows=text.replaceFirst("^\\uFEFF","").lines().toList();
        if (rows.size()<2 || rows.size()>5001 || !"project,month,reference,input,output,usd".equals(rows.getFirst()))
            throw bad("请求账单需按模板提供 1 至 5000 行明细");
        var entries=new ArrayList<ModelBills.Entry>();
        for (int i=1;i<rows.size();i++) {
            var v=rows.get(i).split(",",-1);
            if (v.length!=6 || !v[0].equals(project) || !v[1].equals(month) || !v[2].matches("[a-zA-Z0-9._:-]{1,160}")
                    || !v[3].matches("[0-9]{1,9}") || !v[4].matches("[0-9]{1,9}")
                    || !v[5].matches("[0-9]{1,10}([.][0-9]{1,8})?")) throw bad("请求明细的项目、月份或格式错误，行号 "+(i+1));
            entries.add(new ModelBills.Entry(v[2],Integer.valueOf(v[3]),Integer.valueOf(v[4]),new BigDecimal(v[5])));
        }
        return new Feed(project,TikTokShop.digest(text),entries);
    }
    JsonNode readPage(HttpRequest request) throws IOException,InterruptedException {
        var res=client.send(request,HttpResponse.BodyHandlers.ofInputStream());
        try (var body=res.body()) {
            byte[] data=body.readNBytes(1048577);
            if (res.statusCode()!=200 || data.length>1048576) throw conflict("账单读取失败，请核对供应商项目、权限和限流");
            return s.json.readTree(data);
        }
    }
    private String live(String tenant,YearMonth month,Map<LocalDate,?> days,String resource,
                        java.util.function.BiConsumer<JsonNode,String> consume) {
        if (!month.isBefore(YearMonth.now(ZoneOffset.UTC))) throw bad("正式账单仅可读取已结束的 UTC 月");
        if (!Files.isRegularFile(file)) throw conflict("未配置模型供应商账单项目");
        try {
            var config=s.json.readTree(Files.readString(file));
            String project=project(config.path("projects"),tenant),key=field(config,"adminKey");
            verifyPeriod(tenant,project,month);
            if (!key.matches("[!-~]{1,1024}")) throw conflict("账单配置无效");
            long from=month.atDay(1).toEpochDay()*86400;
            long to=month.plusMonths(1).atDay(1).toEpochDay()*86400;
            String url="https://api.openai.com/v1/organization/"+resource+"?bucket_width=1d&limit=31&group_by=project_id&project_ids="
                    +project+"&start_time="+from+"&end_time="+to;
            String next="";
            var seen=new HashSet<String>();
            do {
                var req=HttpRequest.newBuilder(URI.create(url+next)).header("Authorization","Bearer "+key)
                        .timeout(Duration.ofSeconds(12)).GET().build();
                var page=readPage(req);
                if (page==null || !page.path("has_more").isBoolean()) throw conflict("账单分页不完整");
                consume.accept(page,project);
                if (!page.get("has_more").asBoolean()) break;
                String cursor=field(page,"next_page");
                if (!page.get("next_page").isTextual()) throw conflict("账单游标无效");
                if (!seen.add(cursor) || seen.size()>30 || cursor.length()>2048) throw conflict("账单分页异常");
                next="&page="+URLEncoder.encode(cursor, StandardCharsets.UTF_8);
            } while (true);
            if (days.size()!=month.lengthOfMonth()) throw conflict("供应商未返回整月数据，未保存部分结果");
            return project;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();throw conflict("账单读取中断");
        } catch (IOException e) { throw conflict("无法读取账单，请检查账单配置与网络"); }
    }

    record Tokens(long requests,long input,long output,long cached) {
        static final Tokens EMPTY=new Tokens(0,0,0,0);
    }
    record Usage(String project,SortedMap<LocalDate,Tokens> days) {}
    private static long count(JsonNode row,String key) {
        var n=row.path(key);
        if (!n.isIntegralNumber() || !n.canConvertToLong() || n.longValue()<0 || n.longValue()>100_000_000_000_000L)
            throw conflict("供应商用量字段无效 "+key);
        return n.longValue();
    }
    static void appendUsage(JsonNode page,String project,YearMonth month,Map<LocalDate,Tokens> days) {
        if (!page.path("data").isArray() || !page.path("has_more").isBoolean()) throw conflict("用量分页不完整");
        for (var bucket:page.get("data")) {
            long start=count(bucket,"start_time");
            LocalDate day=LocalDate.ofEpochDay(start/86400);
            var results=bucket.path("results");
            if (start%86400!=0 || count(bucket,"end_time")!=start+86400 || !month.equals(YearMonth.from(day))
                    || days.containsKey(day) || !results.isArray() || results.size()>1) throw conflict("用量账期或项目分组异常");
            var tokens=Tokens.EMPTY;
            for (var row:results) {
                if (!project.equals(field(row,"project_id")) ||
                        !"organization.usage.completions.result".equals(field(row,"object"))) throw conflict("项目或用量类型不匹配");
                tokens=new Tokens(count(row,"num_model_requests"),count(row,"input_tokens"),count(row,"output_tokens"),
                        count(row,"input_cached_tokens"));
                if (tokens.cached>tokens.input) throw conflict("缓存用量超过输入");
            }
            days.put(day,tokens);
        }
    }
    Usage usage(String tenant,String engine,YearMonth month) {
        var days=new TreeMap<LocalDate,Tokens>();
        if ("REPLAY".equals(engine) && demo) {
            for (int i=1;i<=month.lengthOfMonth();i++) days.put(month.atDay(i),i==1?new Tokens(1,100,30,40):Tokens.EMPTY);
            return new Usage("demo-"+tenant,days);
        }
        if (!"LIVE".equals(engine)) throw conflict("未启用模拟计量");
        String project=live(tenant,month,days,"usage/completions",(page,id)->appendUsage(page,id,month,days));
        return new Usage(project,days);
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
        } else if ("LIVE".equals(engine)) project=live(tenant,period,days,"costs",(page,id)->append(page,id,period,days));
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
