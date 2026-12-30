package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import org.apache.commons.csv.*;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import java.io.*;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.security.*;
import java.time.*;
import java.util.*;
import static cn.ecom.pilot.Store.bad;

@Service
class Materials {
    static final Set<String> BOOKS=Set.of("ORDER_BOOK","STOCK_BOOK","SETTLEMENT_BOOK");
    static final Set<String> BUSINESS=Set.of("SALES","OBSERVATION","ORDER_BOOK","STOCK_BOOK","SETTLEMENT_BOOK","PERFORMANCE","PAYOUT_BOOK","BANK_BOOK");
    static final List<String> EXTERNAL_COSTS=List.of("goods_cost","external_logistics","external_ads","external_after_sale");
    static final List<String> COST = List.of("price","purchase","freight_low","freight_high","fees","after_sale","ad","target","fx_rate");
    static final List<String> ACTUAL = List.of("net_sales","product_cost","logistics","fees","ads","after_sale");
    private static final Map<String,List<String>> HEADERS = Map.of(
            "PAYOUT_BOOK",List.of("platform_shop_id","market","cycle_start","cycle_end","posted_on","payout_id","statement_id","transaction_id","currency","amount"),
            "BANK_BOOK",List.of("platform_shop_id","market","cycle_start","cycle_end","posted_on","payout_id","receipt_id","currency","amount"),
            "PERFORMANCE",List.of("market","business_date","currency","revision_at"),
            "ORDER_BOOK",List.of("platform_shop_id","market","business_date","order_id","currency","total_amount"),
            "SETTLEMENT_BOOK",List.of("platform_shop_id","market","business_date","order_id","currency","settlement_amount"),
            "STOCK_BOOK",List.of("platform_shop_id","market","observed_at","sku_id","warehouse_id","available_quantity"),
            "QUOTE",List.of("sku","name","spec","market","currency","purchase_currency","moq","valid_until"),
            "EVIDENCE",List.of("sku","spec","market","source","collected_on","sample","demand","competitor","complaint"),
            "OBSERVATION",List.of("business_date","sku","market"),
            "SALES",List.of("order_id","sku","market","currency","order_date","revision_at","net_sales","product_cost","logistics","fees","ads","after_sale"));
    private final Store s;
    private final org.springframework.data.redis.core.StringRedisTemplate cache;
    private final boolean cacheEnabled;
    Materials(Store s,org.springframework.data.redis.core.StringRedisTemplate cache,
              @org.springframework.beans.factory.annotation.Value("${ecom.material-cache:true}") boolean cacheEnabled) {
        this.s=s; this.cache=cache; this.cacheEnabled=cacheEnabled;
    }
    Map<String,Object> upload(String tenant, String shop, String kind, MultipartFile file) {
        return upload(tenant,shop,kind,file,null);
    }
    Map<String,Object> upload(String tenant,String shop,String kind,MultipartFile file,String actor) {
        if (file.isEmpty() || file.getSize()>MaterialArchive.MAX_BYTES) throw bad("请上传不超过 4 MB 的 CSV 或 XLSX 文件");
        try { return ingest(tenant,shop,kind,file.getOriginalFilename(),file.getBytes(),actor); }
        catch (IOException e) { throw bad("无法读取资料文件"); }
    }
    Map<String,Object> ingest(String tenant,String shop,String kind,String source,byte[] raw,String actor) {
        if (!HEADERS.containsKey(kind)) throw bad("资料类型无效");
        var store=s.one("select market,enabled from shop where tenant=? and id=?",tenant,shop);
        if (!Boolean.TRUE.equals(store.get("enabled"))) throw bad("店铺已撤权");
        String filename=Objects.toString(source,"报价.csv").replaceAll("[\\p{Cntrl}/\\\\]","_");
        boolean excel=filename.toLowerCase(Locale.ROOT).endsWith(".xlsx");
        if ((!excel && !filename.toLowerCase(Locale.ROOT).endsWith(".csv")) || filename.length()>180 || raw.length==0 || raw.length>MaterialArchive.MAX_BYTES)
            throw bad("请上传不超过 4 MB 的 CSV 或 XLSX 文件");
        try {
            String csv=excel?WorkbookInput.csv(raw,rowLimit(kind)):StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
            String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
            List<Map<String,String>> rows=parse(kind,csv,store.get("market").toString());
            String id=Store.id();
            s.lockWorkspace(tenant);
            var prior=s.db.queryForList("select id from material where tenant=? and shop_id=? and kind=? and digest=?",
                    String.class,tenant,shop,kind,digest);
            if (!prior.isEmpty() && actor!=null) s.checkMaterial(actor,prior.getFirst());
            if (!prior.isEmpty()) return Map.of("id",prior.getFirst(),"duplicate",true,"count",rows.size());
            s.db.update("""
                insert into material(tenant,id,shop_id,kind,filename,digest,raw_file,row_data,row_count,created_by,archive_pending)
                values (?,?,?,?,?,?,?,?,?,?,?)
                """,tenant,id,shop,kind,filename,digest,raw,s.encode(rows),rows.size(),actor,raw.length>1048576);
            if (kind.equals("PERFORMANCE")) for (int i=0;i<rows.size();i++) ShopPerformance.save(s,tenant,shop,id,i+2,rows.get(i));
            if (kind.equals("SALES")) for (int i=0;i<rows.size();i++) saveOrder(tenant,shop,id,i+2,rows.get(i));
            if (kind.equals("OBSERVATION")) for (int i=0;i<rows.size();i++) {
                var row=rows.get(i);
                s.db.update("insert into daily_observation(tenant,shop_id,business_date,sku,material_id,line,data) values (?,?,?,?,?,?,?)",
                        tenant,shop,LocalDate.parse(row.get("business_date")),row.get("sku"),id,i+2,s.encode(row));
            }
            return Map.of("id",id,"duplicate",false,"count",rows.size());
        } catch (CharacterCodingException e) { throw bad("CSV 编码须为 UTF-8"); }
        catch (IOException e) { throw bad("无法读取资料文件"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static int rowLimit(String kind) {
        return "PAYOUT_BOOK".equals(kind) || "BANK_BOOK".equals(kind)?1000:500;
    }
    static List<Map<String,String>> parse(String kind, String csv, String market) throws IOException {
        var result=new ArrayList<Map<String,String>>();
        var identities=new HashSet<List<String>>();
        try (var p=CSVFormat.RFC4180.builder().setHeader().setSkipHeaderRecord(true).setTrim(true)
                .setIgnoreEmptyLines(true).setDuplicateHeaderMode(DuplicateHeaderMode.DISALLOW).build()
                .parse(new StringReader(csv.startsWith("\uFEFF") ? csv.substring(1) : csv))) {
            if (!p.getHeaderNames().containsAll(HEADERS.get(kind))) throw bad("缺少必需列，格式请参照该类型的 CSV 样例");
            for (CSVRecord rec:p) {
                if (result.size()>=rowLimit(kind) || !rec.isConsistent()) throw bad("最多支持 "+rowLimit(kind)+" 条记录，各行列数须与表头一致");
                var row=rec.toMap();
                try {
                    if (row.size()>35 || row.values().stream().anyMatch(v -> v.length()>1200)) throw new IllegalArgumentException();
                    if (row.getOrDefault("sku","").length()>160 || row.getOrDefault("spec","").length()>350 ||
                        row.getOrDefault("order_id","").length()>160 || row.getOrDefault("line_id","").length()>160)
                        throw new IllegalArgumentException();
                    if (!market.equals(row.get("market"))) throw new IllegalArgumentException();
                    for (String key:HEADERS.get(kind))
                        if (row.get(key).isBlank() && !(kind.equals("EVIDENCE") && List.of("demand","complaint","competitor").contains(key)))
                            throw new IllegalArgumentException();
                    switch (kind) {
                        case "PAYOUT_BOOK","BANK_BOOK" -> {
                            boolean seller=kind.equals("PAYOUT_BOOK");
                            if (row.get("payout_id").length()>160) throw bad("打款编号不可超过 160 个字符");
                            var from=LocalDate.parse(row.get("cycle_start"));
                            var to=LocalDate.parse(row.get("cycle_end"));
                            var date=LocalDate.parse(row.get("posted_on"));
                            if (to.isBefore(from) || (seller && (date.isBefore(from)||date.isAfter(to))))
                                throw bad("平台结算日期需位于有效账期内");
                            if (!identities.add(List.of(row.get(seller?"transaction_id":"receipt_id")))) throw bad("交易或流水编号重复");
                            if (!result.isEmpty()) for (String key:List.of("platform_shop_id","cycle_start","cycle_end"))
                                if (!row.get(key).equals(result.getFirst().get(key))) throw bad("同一文件只能包含同一店铺及账期");
                            Currency.getInstance(row.get("currency"));
                            decimal(row.get("amount"),true);
                        }
                        case "PERFORMANCE" -> ShopPerformance.validate(row);
                        case "SETTLEMENT_BOOK" -> {
                            if (row.get("order_id").length()>80 || row.get("platform_shop_id").length()>80)
                                throw new IllegalArgumentException();
                            LocalDate.parse(row.get("business_date"));
                            Currency.getInstance(row.get("currency"));
                            decimal(row.get("settlement_amount"),true);
                            if (group(row,EXTERNAL_COSTS)) for (String cost:EXTERNAL_COSTS) decimal(row.get(cost),false);
                            if (!identities.add(List.of(row.get("order_id")))) throw bad("结算核对表每个订单须唯一");
                        }
                        case "ORDER_BOOK","STOCK_BOOK" -> {
                            for (String key:List.of("platform_shop_id","order_id","sku_id","warehouse_id"))
                                if (row.getOrDefault(key,"").length()>80) throw new IllegalArgumentException();
                            if (kind.equals("ORDER_BOOK")) {
                                LocalDate.parse(row.get("business_date")); Currency.getInstance(row.get("currency")); decimal(row.get("total_amount"),false);
                                if (!identities.add(List.of(row.get("order_id")))) throw bad("订单核对表每个订单须唯一");
                            } else {
                                Instant.parse(row.get("observed_at"));
                                for (String key:List.of("available_quantity","committed_quantity"))
                                    if (!row.getOrDefault(key,"").isBlank() && Long.parseLong(row.get(key))<0) throw new IllegalArgumentException();
                                if (!identities.add(List.of(row.get("sku_id"),row.get("warehouse_id")))) throw bad("同一 SKU 与仓库在库存核对表中须唯一");
                            }
                        }
                        case "QUOTE" -> {
                            for (var field:row.entrySet()) if (field.getKey().matches("(name|spec|use|audience|material|dimensions|test_result)_(en|zh)")
                                    && field.getValue().length()>140) throw new IllegalArgumentException();
                            Currency.getInstance(row.get("currency")); Currency.getInstance(row.get("purchase_currency"));
                            LocalDate.parse(row.get("valid_until")); positiveInt(row.get("moq"));
                            for (String key:COST) if (!row.getOrDefault(key,"").isBlank()) decimal(row.get(key),false);
                            if (!row.getOrDefault("fx_date","").isBlank()) LocalDate.parse(row.get("fx_date"));
                            var low=row.getOrDefault("freight_low",""); var high=row.getOrDefault("freight_high","");
                            if (!low.isBlank() && !high.isBlank() && new BigDecimal(high).compareTo(new BigDecimal(low))<0)
                                throw new IllegalArgumentException();
                            if (!identities.add(List.of(row.get("sku"),row.get("spec")))) throw bad("同一报价批次的 SKU 与规格须唯一");
                        }
                        case "EVIDENCE" -> { positiveInt(row.get("sample")); LocalDate.parse(row.get("collected_on")); }
                        case "OBSERVATION" -> {
                            LocalDate.parse(row.get("business_date"));
                            if (!identities.add(List.of(row.get("business_date"),row.get("sku")))) throw bad("同批次同日同 SKU 的经营观察须合并为一行");
                            boolean platform=group(row,StockPlanning.PLATFORM);
                            boolean inbound=group(row,StockPlanning.INBOUND),rush=group(row,StockPlanning.RUSH);
                            boolean stock=group(row,platform?List.of("avg_daily_units","replenishment_days"):
                                    List.of("available_units","avg_daily_units","replenishment_days"));
                            if ((platform || inbound || rush) && !stock) throw bad("请补齐销量和常规补货周期");
                            if (platform) {
                                if (!Set.of("DEMO","LIVE").contains(row.get("stock_mode")) || !row.getOrDefault("available_units","").isBlank())
                                    throw bad("平台库存须明确选择 DEMO 或 LIVE，并留空手工可售量");
                                for (String k:StockPlanning.PLATFORM) if (row.get(k).length()>80) throw new IllegalArgumentException();
                            }
                            if (inbound || rush) {
                                for (String k:List.of("inbound_units","inbound_days","rush_units","rush_days"))
                                    if (!row.getOrDefault(k,"").isBlank()) positiveInt(row.get(k));
                                if (rush) {
                                    decimal(row.get("rush_fee"),false);
                                    decimal(row.get("unit_contribution"),true);
                                    Currency.getInstance(row.get("rush_currency"));
                                }
                            }
                            boolean feedback=group(row,List.of("feedback_sample","issue_count","issue_reason"));
                            if (!stock && !feedback) throw new IllegalArgumentException();
                            if (stock) {
                                for (String key:platform?List.of("replenishment_days"):List.of("available_units","replenishment_days")) {
                                    int n=Integer.parseInt(row.get(key));
                                    if (n<0 || n>10_000_000) throw new IllegalArgumentException();
                                }
                                decimal(row.get("avg_daily_units"),false);
                            }
                            if (feedback) {
                                positiveInt(row.get("feedback_sample"));
                                int count=Integer.parseInt(row.get("issue_count"));
                                if (count<0 || count>Integer.parseInt(row.get("feedback_sample"))) throw new IllegalArgumentException();
                            }
                        }
                        case "SALES" -> {
                            if (!List.of("","0","1").contains(row.getOrDefault("refunded",""))) throw new IllegalArgumentException();
                            String returned=row.getOrDefault("returned","");
                            if (!List.of("","0","1").contains(returned)) throw bad("退货标记须为 0、1 或留空");
                            String reason=row.getOrDefault("return_reason","");
                            if (!reason.isBlank() && (!returned.equals("1") || reason.length()>120))
                                throw bad("退货原因限 120 字，且只填写已退货行");
                            Currency.getInstance(row.get("currency")); LocalDate.parse(row.get("order_date"));
                            if (!row.getOrDefault("quantity","").isBlank()) positiveInt(row.get("quantity"));
                            Instant revised=Instant.parse(row.get("revision_at"));
                            if (revised.isAfter(Instant.now())) throw new IllegalArgumentException();
                            for (String key:ACTUAL) decimal(row.get(key),key.equals("net_sales"));
                        }
                        default -> throw bad("资料类型无效");
                    }
                } catch (IllegalArgumentException | DateTimeException e) {
                    throw bad("第 "+(rec.getRecordNumber()+1)+" 行的必填项、站点、日期、币种、样本数或金额无效");
                }
                result.add(row);
            }
        } catch (IllegalArgumentException | UncheckedIOException e) { throw bad("CSV 表头或引号格式无效"); }
        if (result.isEmpty() && !BOOKS.contains(kind)) throw bad("文件中没有数据行");
        return result;
    }
    private static boolean group(Map<String,String> row,List<String> keys) {
        long present=keys.stream().filter(k->!row.getOrDefault(k,"").isBlank()).count();
        if (present!=0 && present!=keys.size()) throw bad("请填齐同组字段 "+String.join("、",keys));
        return present!=0;
    }
    private static void positiveInt(String value) {
        int n=Integer.parseInt(value);
        if (n<1 || n>10_000_000) throw new IllegalArgumentException();
    }
    private static void decimal(String value,boolean signed) {
        BigDecimal d=new BigDecimal(value);
        if ((!signed && d.signum()<0) || d.scale()<0 || d.scale()>6 || d.precision()-d.scale()>10)
            throw new IllegalArgumentException();
    }
    private void saveOrder(String tenant,String shop,String batch,int line,Map<String,String> row) {
        String body=s.encode(row);
        String lineId=row.getOrDefault("line_id","").isBlank()?row.get("sku"):row.get("line_id");
        var revision=java.sql.Timestamp.from(Instant.parse(row.get("revision_at")).truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        var prior=s.db.queryForList("""
            select data from order_revision where tenant=? and shop_id=? and order_id=? and line_id=? and revision_at=?
            """,String.class,tenant,shop,row.get("order_id"),lineId,revision);
        if (!prior.isEmpty()) {
            if (!row.equals(s.decode(prior.getFirst(),new TypeReference<Map<String,String>>(){})))
                throw bad("订单 "+row.get("order_id")+" 的同一修订时间存在不同内容，请提供新的修订时间");
            return;
        }
        String units=row.getOrDefault("quantity","");
        s.db.update("""
            insert into order_revision(tenant,shop_id,order_id,line_id,revision_at,material_id,line,data,business_date,
            sku,currency,quantity,net_sales,product_cost,logistics,fees,ads,after_sale,spec,refunded)
            values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,tenant,shop,row.get("order_id"),lineId,revision,batch,line,body,LocalDate.parse(row.get("order_date")),
                row.get("sku"),row.get("currency"),units.isBlank()?null:Integer.valueOf(units),
                new BigDecimal(row.get("net_sales")),new BigDecimal(row.get("product_cost")),new BigDecimal(row.get("logistics")),
                new BigDecimal(row.get("fees")),new BigDecimal(row.get("ads")),new BigDecimal(row.get("after_sale")),row.getOrDefault("spec",""),
                row.getOrDefault("refunded","").isEmpty()?null:"1".equals(row.get("refunded")));
    }
    List<Map<String,String>> rows(String id,String kind,String shop) {
        if (id==null) return List.of();
        String tenant=s.tenant();
        // Resolve immutable source and ownership in MySQL even on a cache hit.
        s.one("select id from material where tenant=? and shop_id=? and kind=? and id=?",tenant,shop,kind,id);
        String key="ecom:"+tenant+":material:"+shop+":"+kind+":"+id;
        TypeReference<List<Map<String,String>>> type=new TypeReference<>(){};
        if (cacheEnabled) {
            try {
                String cached=cache.opsForValue().get(key);
                if (cached!=null) return s.decode(cached,type);
            } catch (org.springframework.dao.DataAccessException | IllegalStateException ignored) { /* read through */ }
        }
        String body=(String)s.one("select row_data from material where tenant=? and id=?",tenant,id).get("row_data");
        if (cacheEnabled) org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() {
                        try { cache.opsForValue().set(key,body,Duration.ofMinutes(20)); }
                        catch (org.springframework.dao.DataAccessException ignored) { /* MySQL remains authoritative */ }
                    }
                });
        return s.decode(body,type);
    }
}
