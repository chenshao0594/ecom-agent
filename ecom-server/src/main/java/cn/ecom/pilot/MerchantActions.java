package cn.ecom.pilot;

import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import java.math.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import static cn.ecom.pilot.ActionGateway.*;
import static cn.ecom.pilot.Store.*;

@Service
class MerchantActions {
    record DraftSpec(@NotBlank @Pattern(regexp="[0-9]{1,40}") String category,
                     @NotBlank @Pattern(regexp="[a-zA-Z0-9_./~-]{1,250}") String imageUri,
                     @NotBlank @Pattern(regexp="[0-9]{1,40}") String warehouse,
                     @NotNull @Positive @Digits(integer=4,fraction=3) BigDecimal kilograms,
                     @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                     @Valid DraftVariants variants,
                     @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                     @Size(max=700000) String imageData,
                     @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                     @Size(max=9) List<@NotBlank @Pattern(regexp="[0-9]{1,40}") String> extraWarehouses,
                     @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                     @Size(max=8) List<@NotBlank @Pattern(regexp="[a-zA-Z0-9_./~-]{1,250}") String> gallery,
                     @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                     @Size(max=8) List<@NotBlank @Size(max=700000) String> galleryData) {}
    record Proposal(@NotNull UUID requestId,@NotNull Kind kind,@NotNull Mode mode,
            @NotBlank @Pattern(regexp="[A-Za-z0-9][A-Za-z0-9_-]{0,79}") String objectId,
            @Pattern(regexp="[0-9]{1,40}") String skuId,@Size(max=64) String productId,
            @DecimalMin("0.000001") @Digits(integer=12,fraction=6) BigDecimal amount,
            @Pattern(regexp="[A-Z]{3}") String currency,@Min(1) @Max(1000000) Integer quantity,
            @Size(max=100) String supplier,@Size(max=500) String listingChecks,
            @Min(1) @Max(10080) int validMinutes,@NotBlank @Size(max=600) String reason,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            @Size(max=64) String experimentId,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            @Valid DraftSpec draftSpec,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            UUID crossSource) {}
    record Decision(@Min(1) int version,@NotBlank @Size(max=600) String note) {}
    record Outcome(@Min(1) int version,@NotNull LocalDate observedOn,@NotBlank @Size(max=300) String source,
                   @NotBlank @Size(max=600) String finding) {}
    record Plan(Target target,Map<String,String> desired,String product) {}
    record Context(String tenant,String shop,String actor) {}
    private static final TypeReference<Map<String,String>> STRINGS=new TypeReference<>(){};
    private static final TypeReference<Map<String,Object>> OBJECT=new TypeReference<>(){};
    private static final TypeReference<Observation> SNAPSHOT=new TypeReference<>(){};
    private static final Set<String> HOLD=Set.of("APPROVED","SENDING","SUBMITTED","UNCERTAIN");
    private static final Set<String> ISSUED=Set.of("SENDING","SUBMITTED","CONFIRMED","REVIEWED","UNCERTAIN","NO_EFFECT");
    private static final String FIELDS="a.id,a.tenant,a.shop_id,a.kind,a.source_mode,a.account_id,a.object_id,a.sku_id,a.product_id,"
            +"a.reason,a.requester,a.approver,a.expires_at,a.created_at,a.changed_at,a.state,a.revision,a.before_data,a.proposed,a.submit_ref,"
            +"sh.market,sh.enabled as shop_enabled";
    private final Store s;
    private final ActionGateway gateway;
    MerchantActions(Store s,ActionGateway gateway) { this.s=s; this.gateway=gateway; }

    <T> T access(Context c,boolean write,Supplier<T> work) {
        return s.feature(c.tenant,c.actor,c.shop,write,"execution",()->{
            s.checkShop(c.actor,c.shop);
            return work.get();
        });
    }
    private void checkKind(Context c,Kind kind) {
        if (kind!=Kind.AD_BUDGET) s.require(c.tenant,c.actor,"research");
        if (kind==Kind.PURCHASE) s.require(c.tenant,c.actor,"procurement");
    }
    Map<String,Object> overview(Context c,int offset) {
        return access(c,false,()->{
            boolean research=s.entitled(c.tenant,"research");
            boolean purchase=research && s.entitled(c.tenant,"procurement");
            var rows=s.db.queryForList("select id,kind,source_mode,object_id,state,requester,approver,revision,reason,expires_at,created_at "
                    +"from merchant_action where tenant=? and shop_id=? and "+s.scope(c.actor,"action","requester")+" and (product_id is null or ?) and (kind<>'PURCHASE' or ?) "
                    +"and (kind<>'AD_BUDGET' or product_id is null or ?) order by seq desc limit 26 offset ?",
                    c.tenant,c.shop,research,purchase,s.entitled(c.tenant,"diagnosis"),offset);
            var modes=gateway.modes(c.tenant,c.shop,purchase);
            if (!research) modes.keySet().removeIf(k->k!=Kind.AD_BUDGET);
            String currency=ListingRules.draftCurrency((String)s.one("select market from shop where tenant=? and id=?",c.tenant,c.shop).get("market"));
            if (currency.isEmpty()) modes.remove(Kind.CREATE_DRAFT);
            return Map.of("draftCurrency",currency,"rows",rows.stream().limit(25).toList(),"more",rows.size()>25,"modes",modes,
                    "products",research?s.db.queryForList("select id,sku,spec,draft_version from product where tenant=? and shop_id=? and "+s.productsFor(c.actor,"task_id")+" order by sku,spec",c.tenant,c.shop):List.of());
        });
    }
    private Map<String,Object> row(Context c,String id) {
        return s.one("select "+FIELDS+" from merchant_action a join shop sh on sh.tenant=a.tenant and sh.id=a.shop_id "
                +"where a.tenant=? and a.shop_id=? and a.id=?",c.tenant,c.shop,id);
    }
    private Map<String,Object> checked(Context c,String id) {
        s.one("select id from merchant_action where tenant=? and shop_id=? and id=? and "+s.scope(c.actor,"action","requester"),c.tenant,c.shop,id);
        var r=row(c,id);
        checkKind(c,Kind.valueOf((String)r.get("kind")));
        if ("AD_BUDGET".equals(r.get("kind")) && r.get("product_id")!=null) checkExperiment(c);
        return r;
    }
    private void openShop(Context c) {
        if (!Boolean.TRUE.equals(s.one("select enabled from shop where tenant=? and id=?",c.tenant,c.shop).get("enabled")))
            throw conflict("店铺已停用");
    }
    Map<String,Object> detail(Context c,String id) {
        return access(c,false,()->{
            var r=checked(c,id);
            r.put("before_data",s.decode(r.get("before_data"),SNAPSHOT));
            var proposed=s.decode(r.get("proposed"),STRINGS);
            // Action readers may have no permission to know whether an experiment has ledger snapshots.
            proposed.remove(AdExperiments.CONTRIBUTION_REVISION);
            if (proposed.containsKey("crossSource") && !validCross(c.actor,(String)r.get("product_id"),proposed)) {
                proposed.remove("crossSource");
                proposed.remove("crossBinding");
            }
            r.put("proposed",proposed);
            if (proposed.containsKey("imageDigest")) r.put("image",s.one(
                    "select content,remote_uri,upload_ref from draft_image where tenant=? and action_id=?",c.tenant,id));
            if (proposed.containsKey("galleryDigests")) r.put("galleryImages",galleryImages(c.tenant,id));
            var events=s.db.queryForList("select revision,state,actor,note,evidence,created_at from merchant_action_event where tenant=? and action_id=? order by revision",c.tenant,id);
            events.forEach(e->e.put("evidence",s.decode(e.get("evidence"),OBJECT)));
            r.put("events",events);
            if ("PUBLISH".equals(r.get("kind"))) {
                var times=new LinkedHashMap<String,Instant>();
                if (s.rbac.has(c.tenant,c.actor,"ecom:task:query")) {
                    var source=s.db.queryForList("""
                            select t.created_at, (select min(e.created_at) from task_event e
                            where e.tenant=t.tenant and e.task_id=t.id and e.code='DELIVERED') as delivered
                            from task t where t.tenant=? and t.shop_id=? and t.id=? and
                            """+s.scope(c.actor,"task","t.owner_login"),c.tenant,c.shop,proposed.get("sourceTask"));
                    if (!source.isEmpty()) {
                        times.put("START",((Timestamp)source.getFirst().get("created_at")).toInstant());
                        if (source.getFirst().get("delivered") instanceof Timestamp delivered) times.put("DELIVERED",delivered.toInstant());
                    }
                }
                if (!times.containsKey("START")) proposed.remove("sourceTask");
                for (var event:events) times.putIfAbsent((String)event.get("state"),((Timestamp)event.get("created_at")).toInstant());
                r.put("timing",timing(times));
            }
            return r;
        });
    }
    // Use the source task fixed at application time. Later edits and reviews must not move the endpoints.
    static Map<String,Long> timing(Map<String,Instant> times) {
        var result=new LinkedHashMap<String,Long>();
        var nodes=List.of("START","DELIVERED","PENDING","APPROVED","SENDING","CONFIRMED");
        var names=List.of("research","preparation","approval","executionWait","verification");
        for (int i=0;i<names.size();i++) elapsed(result,names.get(i),times.get(nodes.get(i)),times.get(nodes.get(i+1)));
        elapsed(result,"total",times.get("START"),times.get("CONFIRMED"));
        return result;
    }
    private static void elapsed(Map<String,Long> result,String label,Instant start,Instant end) {
        if (start!=null && end!=null && !end.isBefore(start)) result.put(label,Duration.between(start,end).toMillis());
    }
    private String replay(Context c,Proposal in,String hash) {
        var found=s.db.queryForList("select id,request_hash from merchant_action where tenant=? and shop_id=? and request_key=? and "
                +s.scope(c.actor,"action","requester"),
                c.tenant,c.shop,in.requestId.toString());
        if (found.isEmpty()) return null;
        if (!hash.equals(found.getFirst().get("request_hash"))) throw conflict("此请求号已用于另一份方案");
        return (String)found.getFirst().get("id");
    }
    private void checkExperiment(Context c) {
        s.require(c.tenant,c.actor,"research");
        s.require(c.tenant,c.actor,"diagnosis");
    }
    record Preview(@NotNull Mode mode,@NotBlank @Pattern(regexp="[0-9]{1,40}") String objectId,
                   @NotBlank @Pattern(regexp="[0-9]{1,40}") String skuId,@NotBlank @Size(max=64) String productId) {}
    Object preview(Context c,Preview in) {
        var input=new Proposal(UUID.randomUUID(),Kind.PUBLISH,in.mode,in.objectId,in.skuId,in.productId,
                null,null,null,null,"只读检查",1,"只读检查",null,null,null);
        var plan=access(c,false,()->plan(c,input));
        var observation=read(plan.target);
        return access(c,false,()->{
            if (!plan.equals(plan(c,input))) throw conflict("商品或账号已变化，请重新检查");
            var old=observation.values();
            if (!plan.desired.get("sellerSku").equals(old.get("sellerSku"))) throw conflict("平台 SKU 与商家商品不匹配");
            if (!"DRAFT".equals(old.get("status"))) throw conflict("平台商品不是草稿状态");
            var status=old.get("requiredChecks");
            return Map.of("category",old.get("leafCategory"),"version",plan.desired.get("draftVersion"),
                    "passed","通过".equals(status),"checks",status,"verification",old.getOrDefault("verification","人工核验"),"request",observation.reference());
        });
    }
    String propose(Context c,Proposal in) {
        String hash=TikTokShop.digest(s.encode(in));
        String existing=access(c,true,()->{
            checkKind(c,in.kind);
            if (in.experimentId!=null) checkExperiment(c);
            return replay(c,in,hash);
        });
        if (existing!=null) return existing;
        var plan=access(c,true,()->plan(c,in));
        var image=plan.desired.containsKey("localImage")?DraftImage.check(in.draftSpec.imageData):null;
        var files=in.kind==Kind.CREATE_DRAFT?DraftImage.gallery(in.draftSpec.galleryData,image,
                in.draftSpec.gallery==null?0:in.draftSpec.gallery.size()):List.<DraftImage>of();
        var before=read(plan.target);
        validateBefore(plan,before.values());
        return access(c,true,()->{
            String duplicate=replay(c,in,hash);
            if (duplicate!=null) return duplicate;
            if (!plan.equals(plan(c,in))) throw conflict("资料或账号已变化，请重新生成方案");
            String id=id();
            var t=plan.target;
            if (image!=null) {
                plan.desired.put("imageDigest",TikTokShop.digest(image.data()));
                plan.desired.put("imageType",image.type());
            }
            if (!files.isEmpty()) plan.desired.put("galleryDigests",String.join("\n",files.stream()
                    .map(f->TikTokShop.digest(f.data())).toList()));
            String purchaseKey=t.kind()==Kind.PURCHASE?resource(t):null;
            try {
                s.db.update("""
                    insert into merchant_action(tenant,id,shop_id,request_key,request_hash,kind,source_mode,account_id,object_id,sku_id,product_id,
                    reason,requester,expires_at,state,revision,before_data,proposed,purchase_key)
                    values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,'PENDING',1,?,?,?)""",
                    c.tenant,id,c.shop,in.requestId.toString(),hash,in.kind.name(),in.mode.name(),t.account(),t.object(),t.sku(),plan.product,
                    in.reason.strip(),c.actor,Timestamp.from(Instant.now().plusSeconds(in.validMinutes*60L)),s.encode(before),s.encode(plan.desired),purchaseKey);
            } catch (DuplicateKeyException e) { throw conflict("该采购单编号已登记，请打开原单"); }
            if (image!=null) s.db.update("insert into draft_image(tenant,action_id,content) values(?,?,?)",c.tenant,id,image.data());
            for (int i=0;i<files.size();i++) s.db.update("""
                insert into draft_gallery(tenant,action_id,slot,content,image_type) values(?,?,?,?,?)""",
                    c.tenant,id,i,files.get(i).data(),files.get(i).type());
            append(c,id,1,"PENDING","已记录原值，等待审批",Map.of("source",before.reference()));
            return id;
        });
    }
    private Plan plan(Context c,Proposal in) {
        openShop(c); checkKind(c,in.kind);
        var shop=s.one("select market,time_zone from shop where tenant=? and id=?",c.tenant,c.shop);
        boolean seller=in.kind==Kind.PRICE || in.kind==Kind.PUBLISH;
        if (in.kind==Kind.CREATE_DRAFT) {
            if (in.draftSpec==null || !in.objectId.equals(in.productId) || !ListingRules.draftCurrency((String)shop.get("market")).equals(in.currency))
                throw bad("建稿须选择支持的站点及该站点的销售币种，填写主图、类目、仓库与重量");
            if (!s.db.queryForList("""
                select id from merchant_action where tenant=? and shop_id=? and kind='CREATE_DRAFT' and product_id=?
                and source_mode=? and state not in ('REJECTED','CANCELLED','STALE','EXPIRED','NO_EFFECT')
                """,c.tenant,c.shop,in.productId,in.mode.name()).isEmpty()) throw conflict("该商品已有草稿申请，请核查原申请");
        }
        if (in.kind!=Kind.CREATE_DRAFT && in.kind!=Kind.PURCHASE && !in.objectId.matches("[0-9]{1,40}")) throw bad("平台对象编号须为数字");
        if (seller && in.skuId==null) throw bad("请指定要核对的平台 SKU 编号");
        var t=gateway.target(c.tenant,c.shop,(String)shop.get("market"),in.kind,in.mode,in.objectId,seller?in.skuId:"");
        var desired=new TreeMap<String,String>();
        if (in.crossSource!=null) {
            if (in.kind!=Kind.CREATE_DRAFT && in.kind!=Kind.PUBLISH || in.productId==null) throw bad("跨站操作仅适用于建稿或发布");
            String source=in.crossSource.toString();
            desired.put("crossSource",source);
            desired.put("crossBinding",crossBinding(c.actor,in.productId,source));
        }
        String product=null;
        if (in.experimentId!=null) {
            checkExperiment(c);
            if (in.kind!=Kind.AD_BUDGET) throw bad("仅广告预算可关联实验");
            var data=s.one("select inputs from ad_experiment where tenant=? and shop_id=? and id=? and "+s.scope(c.actor,"experiment","actor"),c.tenant,c.shop,in.experimentId);
            var trial=s.decode(data.get("inputs"),new TypeReference<AdExperiments.Trial>(){});
            if (!trial.campaign().equals(in.objectId) || !trial.currency().equals(in.currency)
                    || (in.mode==Mode.DEMO ? trial.advertiser()!=null : !t.account().equals(trial.advertiser())))
                throw conflict("实验与广告账号、活动或币种不匹配");
            var evidence=AdExperiments.evidence(s,c.shop,in.experimentId);
            if (evidence==null) throw conflict("实验依据已更新或复算资料不可用，请核对订单与日报后重新测算");
            desired.putAll(evidence);
            product=trial.productId();
            s.checkProduct(c.actor,product);
        }
        if (in.kind!=Kind.AD_BUDGET) {
            if (in.productId==null) throw bad("请选择当前店铺的商品档案");
            s.checkProduct(c.actor,in.productId);
            var p=s.one("select id,task_id,sku,candidate,draft,draft_version from product where tenant=? and shop_id=? and id=?",c.tenant,c.shop,in.productId);
            product=(String)p.get("id");
            desired.put("sellerSku",(String)p.get("sku"));
            desired.put("sourceTask",(String)p.get("task_id"));
            if (in.kind==Kind.PUBLISH || in.kind==Kind.CREATE_DRAFT) {
                if (in.kind==Kind.CREATE_DRAFT) {
                    if ("local-upload".equals(in.draftSpec.imageUri)!=(in.draftSpec.imageData!=null))
                        throw bad("请选择已有主图 URI 或上传本机图片");
                    if (in.draftSpec.imageData!=null) {
                        gateway.requireUpload(t);
                        desired.put("localImage","批准后上传本机主图");
                    }
                    desired.put("category",in.draftSpec.category);
                    desired.put("imageUri",in.draftSpec.imageUri);
                    if (in.draftSpec.galleryData!=null && !in.draftSpec.galleryData.isEmpty()) gateway.requireUpload(t);
                    var gallery=in.draftSpec.gallery;
                    if (gallery!=null && !gallery.isEmpty()) {
                        if (gallery.contains("local-upload") || gallery.contains(in.draftSpec.imageUri)
                                || new HashSet<>(gallery).size()!=gallery.size()) throw bad("请提供不同的已授权附图 URI");
                        desired.put("gallery",String.join("\n",gallery));
                    }
                    var warehouses=DraftVariants.combine(in.draftSpec.warehouse,in.draftSpec.extraWarehouses);
                    if (new HashSet<>(warehouses).size()!=warehouses.size()) throw bad("仓库 ID 不能重复");
                    desired.put("warehouse",String.join("|",warehouses));
                    desired.put("kilograms",money(in.draftSpec.kilograms.toPlainString()));
                    desired.put("inventory","0");
                }
                if (p.get("draft")==null || in.listingChecks==null || in.listingChecks.isBlank()) throw bad("须先保存刊登草案并填写类目、图片和资质核查依据");
                var draft=s.decode(p.get("draft"),OBJECT);
                String title=Objects.toString(draft.get("title"),"").strip(), description=Objects.toString(draft.get("description"),"").strip();
                var copyIssues=ListingRules.copyIssues(title,description);
                if (!copyIssues.isEmpty()) throw bad(String.join("，",copyIssues));
                desired.put("title",title); desired.put("description",description); desired.put("draftVersion",p.get("draft_version").toString());
                if (Objects.equals(p.get("task_id"),draft.get("editTask"))) {
                    desired.put("manualChanges",draft.get("manualChanges").toString());
                    desired.put("trackedFrom",draft.get("trackedFrom").toString());
                }
                desired.put("checks",in.listingChecks.strip());
            } else if (in.kind==Kind.PURCHASE) {
                if (in.quantity==null || in.supplier==null || in.supplier.isBlank()) throw bad("请填写供应商和采购数量");
                var basis=s.decode(p.get("candidate"),new TypeReference<Operations.Basis>(){});
                var quote=basis.candidate().quote();
                if (in.quantity<Integer.parseInt(quote.get("moq"))) throw bad("采购数量低于供应商起订量");
                if (LocalDate.parse(quote.get("valid_until")).isBefore(LocalDate.now(ZoneId.of((String)shop.get("time_zone"))))) throw conflict("采购报价已过期");
                String unit=quote.get("purchase");
                if (unit==null || unit.isBlank() || new BigDecimal(unit).signum()<=0) throw bad("报价缺少有效采购单价");
                desired.put("supplier",in.supplier.strip()); desired.put("quantity",in.quantity.toString());
                desired.put("unitPrice",money(unit)); desired.put("currency",quote.get("purchase_currency"));
                desired.put("total",money(new BigDecimal(unit).multiply(BigDecimal.valueOf(in.quantity)).toPlainString()));
                desired.put("validUntil",quote.get("valid_until")); desired.put("quoteBatch",basis.quoteBatch()); desired.put("quoteLine",String.valueOf(basis.candidate().line()));
            }
        }
        if (in.kind==Kind.PRICE || in.kind==Kind.AD_BUDGET || in.kind==Kind.CREATE_DRAFT) {
            if (in.amount==null || in.currency==null) throw bad("请填写目标金额和币种");
            Currency currency;
            try { currency=Currency.getInstance(in.currency); } catch (IllegalArgumentException e) { throw bad("币种无效"); }
            if (in.amount.stripTrailingZeros().scale()>currency.getDefaultFractionDigits()) throw bad("金额超过币种的小数位数");
            desired.put("amount",money(in.amount.toPlainString())); desired.put("currency",in.currency);
        }
        if (in.kind==Kind.CREATE_DRAFT && in.draftSpec.variants!=null) in.draftSpec.variants.bind(desired);
        return new Plan(t,desired,product);
    }
    private Observation read(Target t) {
        try { return gateway.read(t); }
        catch (TikTokShop.Failure e) { throw conflict(e.getMessage()); }
    }
    private void validateBefore(Plan p,Map<String,String> old) {
        var d=p.desired; var kind=p.target.kind();
        if ((kind==Kind.PRICE || kind==Kind.PUBLISH) && !d.get("sellerSku").equals(old.get("sellerSku"))) throw conflict("平台 SKU 与商家商品不匹配");
        if (kind==Kind.PRICE && !"ACTIVATE".equals(old.get("status"))) throw conflict("仅可调整在售商品的 SKU 价格");
        if (kind==Kind.PUBLISH && (!"DRAFT".equals(old.get("status")) || "0".equals(old.get("images")) || "0".equals(old.get("categories"))))
            throw conflict("请选择已经备妥类目和主图的平台草稿");
        if (kind==Kind.PUBLISH && !"通过".equals(old.get("requiredChecks")))
            throw conflict("上架预检未通过，请处理 "+old.get("requiredChecks"));
        if (kind==Kind.AD_BUDGET && !"BUDGET_MODE_DAY".equals(old.get("budgetMode"))) throw conflict("当前活动未采用日预算");
        if (kind==Kind.PURCHASE && !Set.of("UNISSUED","NOT_PLACED").contains(old.get("status"))) throw conflict("该采购单在接收方已存在");
        if (kind!=Kind.CREATE_DRAFT && d.containsKey("amount") && (!d.get("currency").equals(old.get("currency")) || d.get("amount").equals(old.get("amount"))))
            throw conflict("请核对原币种，并填写有变化的目标金额");
    }
    private Target target(Map<String,Object> r) {
        return new Target((String)r.get("tenant"),(String)r.get("shop_id"),(String)r.get("market"),
                Kind.valueOf((String)r.get("kind")),Mode.valueOf((String)r.get("source_mode")),
                (String)r.get("account_id"),(String)r.get("object_id"),(String)r.get("sku_id"));
    }
    private String resource(Target t) {
        String family=switch(t.kind()) { case PRICE,PUBLISH -> "product"; case CREATE_DRAFT -> "draft"; case AD_BUDGET -> "campaign"; case PURCHASE -> "purchase"; };
        return TikTokShop.digest(s.encode(List.of(t.mode(),family,t.account(),t.object())));
    }
    private void admin(Context c) {
        if (!eligible(c,c.actor,true)) throw s.denied(c.tenant,c.actor,c.shop,"此操作需要当前企业管理员批准");
    }
    private boolean eligible(Context c,String login,boolean admin) {
        return login!=null && s.hasShop(login,c.shop) && s.rbac.has(c.tenant,login,admin?"ecom:action:approve":"ecom:action:create");
    }
    private String crossBinding(String actor,String target,String source) {
        String tenant=s.tenant();
        if (!s.rbac.has(tenant,actor,"ecom:product:query") || !s.rbac.has(tenant,actor,"ecom:sync:query"))
            throw conflict("没有跨站同款查看权限");
        s.checkProduct(actor,source);
        s.checkProduct(actor,target);
        var links=s.db.queryForList("""
            select a.group_code,a.revision as source_link,b.revision as target_link,
                   x.shop_id as source_shop,y.shop_id as target_shop,x.draft_version as source_version
            from listing_inventory a join listing_inventory b on a.tenant=b.tenant and a.group_code=b.group_code
            join product x on x.tenant=a.tenant and x.id=a.product_id
            join product y on y.tenant=b.tenant and y.id=b.product_id and x.shop_id<>y.shop_id
            join shop sh on sh.tenant=x.tenant and sh.id=x.shop_id and sh.enabled
            where a.tenant=? and a.product_id=? and b.product_id=? and a.group_code is not null""",tenant,source,target);
        if (links.size()!=1 || !s.hasShop(actor,(String)links.getFirst().get("source_shop"))
                || !s.hasShop(actor,(String)links.getFirst().get("target_shop"))) throw conflict("请核对两个店铺的同款关联与访问权限");
        return TikTokShop.digest(s.encode(new TreeMap<>(links.getFirst())));
    }
    private boolean validCross(String actor,String target,Map<String,String> desired) {
        try { return crossBinding(actor,target,desired.get("crossSource")).equals(desired.get("crossBinding")); }
        catch (org.springframework.web.server.ResponseStatusException unavailable) { return false; }
    }
    private boolean sourceValid(Map<String,Object> r,Map<String,String> d) {
        if (d.containsKey("crossSource") && !validCross((String)r.get("requester"),(String)r.get("product_id"),d)) return false;
        if (r.get("product_id")==null) return true;
        String requester=(String)r.get("requester");
        if (s.db.queryForList("select id from product where tenant=? and id=? and "+s.productsFor(requester,"task_id"),
                r.get("tenant"),r.get("product_id")).isEmpty()) return false;
        if (d.containsKey("experimentId") && s.db.queryForList("select id from ad_experiment where tenant=? and id=? and "
                +s.scope(requester,"experiment","actor"),r.get("tenant"),d.get("experimentId")).isEmpty()) return false;
        if (d.containsKey("experimentId")) {
            var current=AdExperiments.evidence(s,(String)r.get("shop_id"),d.get("experimentId"));
            // Both absent preserves legacy proposals. The first saved snapshot invalidates those proposals too.
            if (current==null || !Objects.equals(current.get(AdExperiments.CONTRIBUTION_REVISION),
                    d.get(AdExperiments.CONTRIBUTION_REVISION))) return false;
        }
        var p=s.one("select p.task_id,p.sku,p.draft_version,sh.time_zone from product p join shop sh on sh.tenant=p.tenant and sh.id=p.shop_id where p.tenant=? and p.shop_id=? and p.id=?",
                r.get("tenant"),r.get("shop_id"),r.get("product_id"));
        if (!Objects.equals(p.get("task_id"),d.get("sourceTask")) || !Objects.equals(p.get("sku"),d.get("sellerSku"))) return false;
        if (d.containsKey("draftVersion") && !d.get("draftVersion").equals(p.get("draft_version").toString())) return false;
        return !d.containsKey("validUntil") || !LocalDate.parse(d.get("validUntil")).isBefore(LocalDate.now(ZoneId.of((String)p.get("time_zone"))));
    }
    private void version(Map<String,Object> r,int v) {
        if (((Number)r.get("revision")).intValue()!=v) throw conflict("操作记录已更新，请刷新后处理");
    }
    private boolean expired(Map<String,Object> r) { return !((Timestamp)r.get("expires_at")).toInstant().isAfter(Instant.now()); }
    void decide(Context c,String id,String decision,Decision d) {
        access(c,true,()->{
            var r=checked(c,id); version(r,d.version);
            boolean cancel=decision.equals("cancel");
            if (!cancel || !c.actor.equals(r.get("requester"))) admin(c);
            if (!("PENDING".equals(r.get("state")) || cancel && "APPROVED".equals(r.get("state")))) throw conflict("当前状态无法进行该决定");
            if (expired(r)) { change(c,r,"EXPIRED","审批有效期已过",Map.of()); return null; }
            if (decision.equals("approve")) {
                openShop(c);
                if (!bound(c,r)) return null;
                if (!eligible(c,(String)r.get("requester"),false)) throw conflict("申请人已失去店铺操作权限");
                if (!sourceValid(r,s.decode(r.get("proposed"),STRINGS))) { change(c,r,"STALE","商品、报价或投放依据已变化，请重新申请",Map.of()); return null; }
                s.db.update("update merchant_action set approver=? where tenant=? and id=?",c.actor,c.tenant,id);
            }
            String next=switch(decision) {case "approve"->"APPROVED";case "reject"->"REJECTED";case "cancel"->"CANCELLED";default->throw bad("审批动作无效");};
            change(c,r,next,d.note.strip(),Map.of());
            return null;
        });
    }
    private boolean stillAuthorized(Context c,Map<String,Object> r) {
        return Boolean.TRUE.equals(r.get("shop_enabled")) && s.entitled(c.tenant,"execution")
                && (r.get("product_id")==null || s.entitled(c.tenant,"research"))
                && (r.get("product_id")==null || !"AD_BUDGET".equals(r.get("kind")) || s.entitled(c.tenant,"diagnosis"))
                && (!"PURCHASE".equals(r.get("kind")) || s.entitled(c.tenant,"procurement"))
                && eligible(c,(String)r.get("requester"),false) && eligible(c,(String)r.get("approver"),true);
    }
    void execute(Context c,String id) {
        var first=access(c,true,()->{
            var r=checked(c,id); if (ISSUED.contains(r.get("state"))) return null;
            if (!"APPROVED".equals(r.get("state"))) throw conflict("请先完成本次审批");
            if (!ready(c,r)) return null;
            return r;
        });
        if (first==null) return;
        var t=target(first);
        Observation observed=read(t);
        boolean claimed=access(c,true,()->{
            var r=checked(c,id);
            if (!"APPROVED".equals(r.get("state")) || !ready(c,r)) return false;
            if (!s.decode(r.get("before_data"),SNAPSHOT).values().equals(observed.values())) {
                change(c,r,"STALE","平台原值已发生变化，请重新申请",observed); return false;
            }
            change(c,r,"SENDING","已占用目标对象，准备提交",observed);
            return true;
        });
        if (!claimed) return;
        String ref;
        var desired=new TreeMap<>(s.decode(first.get("proposed"),STRINGS));
        if (desired.containsKey("imageDigest") || desired.containsKey("galleryDigests")) {
            try {
                if (desired.containsKey("imageDigest")) {
                    String data=(String)s.one("select content from draft_image where tenant=? and action_id=?",c.tenant,id).get("content");
                    if (!TikTokShop.digest(data).equals(desired.get("imageDigest"))) throw conflict("主图已变更");
                    var upload=gateway.upload(t,new DraftImage(data,desired.get("imageType")));
                    String uri=field(upload.data(),"uri");
                    if (!uri.matches("[a-zA-Z0-9_./~-]{1,500}")) throw conflict("主图回执异常");
                    if (!access(c,true,()->{
                        var r=checked(c,id);
                        if (!"SENDING".equals(r.get("state"))) return false;
                        s.db.update("update draft_image set remote_uri=?,upload_ref=? where tenant=? and action_id=?",
                                uri,upload.request(),c.tenant,id);
                        return ready(c,r);
                    })) return;
                    if (desired.getOrDefault("gallery","").lines().anyMatch(uri::equals)) throw conflict("上传主图与附图重复");
                    desired.put("imageUri",uri);
                }
                if (desired.containsKey("galleryDigests") && !uploadGallery(c,id,t,desired)) return;
            } catch (RuntimeException ex) {
                s.scoped(c.tenant,()->{
                    s.lockWorkspace(c.tenant);
                    var r=row(c,id);
                    if ("SENDING".equals(r.get("state"))) change(c,r,"STALE","图片上传未核实，未发送建稿请求，请检查平台素材后重新申请",Map.of());
                    return null;
                });
                return;
            }
        }
        try { ref=gateway.submit(t,desired,id); }
        catch (RuntimeException e) {
            recordDispatch(c,id,null,"提交未获完整回执，请核验接收方记录"); return;
        }
        recordDispatch(c,id,ref,t.mode()==Mode.DOCUMENT?"采购单已签发，等待供应商回执":"接收方已受理，等待独立查询核验");
        if (t.mode()!=Mode.DOCUMENT) verify(c,id);
    }
    private boolean ready(Context c,Map<String,Object> r) {
        if (!s.rbac.has(c.tenant,c.actor,"ecom:action:execute"))
            throw s.denied(c.tenant,c.actor,(String)r.get("id"),"本次执行权限已撤销");
        if (expired(r)) { change(c,r,"EXPIRED","审批有效期已过",Map.of()); return false; }
        if (!stillAuthorized(c,r) || !sourceValid(r,s.decode(r.get("proposed"),STRINGS))) {
            change(c,r,"STALE","人员授权、店铺或商品依据已变更",Map.of()); return false;
        }
        return bound(c,r);
    }
    private boolean bound(Context c,Map<String,Object> r) {
        try { gateway.assertBinding(target(r)); return true; }
        catch (ResponseStatusException | TikTokShop.Failure e) {
            change(c,r,"STALE","平台账号或执行授权已变化，请重新申请",Map.of());
            return false;
        }
    }
    private void recordDispatch(Context c,String id,String ref,String note) {
        s.scoped(c.tenant,()->{
            s.lockWorkspace(c.tenant);
            var r=row(c,id);
            if (!Set.of("SENDING","UNCERTAIN").contains(r.get("state"))) return null;
            if (ref!=null) s.db.update("update merchant_action set submit_ref=? where tenant=? and id=?",ref,c.tenant,id);
            change(c,r,ref==null?"UNCERTAIN":"SUBMITTED",note,ref==null?Map.of():Map.of("reference",ref));
            return null;
        });
    }
    void verify(Context c,String id) {
        verify(c,id,c.actor);
    }
    private void verify(Context c,String id,String verifier) {
        var audit=new Context(c.tenant,c.shop,verifier);
        var r=access(c,true,()->{
            var a=checked(c,id);
            if (Set.of("CONFIRMED","REVIEWED","NO_EFFECT").contains(a.get("state"))) return null;
            if (!Set.of("SUBMITTED","UNCERTAIN").contains(a.get("state"))) throw conflict("当前状态无法核验回执");
            if (!stillAuthorized(c,a)) throw conflict("请恢复店铺和相关成员的授权后核验");
            return a;
        });
        if (r==null) return;
        var t=target(r);
        if (t.mode()==Mode.DOCUMENT) throw conflict("请导入供应商回执进行核验");
        Observation observed;
        try { observed=t.kind()==Kind.CREATE_DRAFT?gateway.readDraft(t,(String)r.get("submit_ref"),s.decode(r.get("proposed"),STRINGS)):read(t); }
        catch (RuntimeException e) {
            access(c,true,()->{var current=checked(c,id); if ("SUBMITTED".equals(current.get("state")))
                    change(audit,current,"UNCERTAIN","接收方状态无法读取，需要复核",Map.of()); return null;});
            return;
        }
        access(c,true,()->{
            var current=checked(c,id);
            if (!Set.of("SUBMITTED","UNCERTAIN").contains(current.get("state"))) return null;
            var desired=s.decode(current.get("proposed"),STRINGS);
            boolean correlated=current.get("submit_ref")!=null || id.equals(observed.values().get("operationId"));
            if (correlated && matches(t,id,desired,observed.values()))
                change(audit,current,"CONFIRMED","接收方状态与审批内容一致",observed);
            else if (correlated && rejectedListing(t,desired,observed.values()))
                change(audit,current,"NO_EFFECT","平台审核未通过，商品未上架",observed);
            else if (t.kind()==Kind.PUBLISH && "PENDING".equals(observed.values().get("status")) && current.get("submit_ref")!=null) {
                if ("SUBMITTED".equals(current.get("state"))) {
                    if (((Timestamp)current.get("changed_at")).toInstant().plus(Duration.ofHours(72)).isAfter(Instant.now())) postpone(c,id);
                    else change(audit,current,"UNCERTAIN","平台审核已超过 72 小时，请负责人跟进",observed);
                }
            }
            else if (!"UNCERTAIN".equals(current.get("state")))
                change(audit,current,"UNCERTAIN","接收方记录尚不能证实本次操作，请核验凭据",observed);
            return null;
        });
    }
    private List<Map<String,Object>> galleryImages(String tenant,String id) {
        return s.db.queryForList("""
            select slot,content,image_type,remote_uri,upload_ref from draft_gallery
            where tenant=? and action_id=? order by slot""",tenant,id);
    }
    private boolean uploadGallery(Context c,String id,Target target,Map<String,String> desired) {
        var rows=galleryImages(c.tenant,id);
        var digests=desired.get("galleryDigests").lines().toList();
        if (rows.size()!=digests.size()) throw conflict("附图数量已变");
        var uris=new ArrayList<>(desired.getOrDefault("gallery","").lines().toList());
        for (int slot=0;slot<rows.size();slot++) {
            var row=rows.get(slot);
            String data=(String)row.get("content");
            if (!digests.get(slot).equals(TikTokShop.digest(data))) throw conflict("附图已变更");
            if (!access(c,true,()->{
                var current=checked(c,id);
                return "SENDING".equals(current.get("state")) && ready(c,current);
            })) return false;
            var upload=gateway.upload(target,new DraftImage(data,(String)row.get("image_type")));
            String uri=field(upload.data(),"uri");
            if (!uri.matches("[a-zA-Z0-9_./~-]{1,500}") || uri.equals(desired.get("imageUri")) || uris.contains(uri))
                throw conflict("附图回执异常或重复");
            if (!access(c,true,()->{
                var current=checked(c,id);
                if (!"SENDING".equals(current.get("state"))) return false;
                if (s.db.update("""
                    update draft_gallery set remote_uri=?,upload_ref=?
                    where tenant=? and action_id=? and slot=? and remote_uri is null""",
                    uri,upload.request(),c.tenant,id,row.get("slot"))!=1) throw conflict("附图已上传");
                return ready(c,current);
            })) return false;
            uris.add(uri);
        }
        desired.put("gallery",String.join("\n",uris));
        return true;
    }
    private boolean imageMatches(Target t,String id,Map<String,String> desired,Map<String,String> observed) {
        Object expected=desired.containsKey("imageDigest")?s.one(
                "select remote_uri from draft_image where tenant=? and action_id=?",t.tenant(),id).get("remote_uri"):desired.get("imageUri");
        var gallery=new ArrayList<>(desired.getOrDefault("gallery","").lines().toList());
        if (desired.containsKey("galleryDigests")) {
            var rows=galleryImages(t.tenant(),id);
            if (rows.size()!=desired.get("galleryDigests").lines().count()) return false;
            for (var row:rows) {
                if (!(row.get("remote_uri") instanceof String uri)) return false;
                gallery.add(uri);
            }
        }
        return expected!=null && expected.equals(observed.get("imageUri"))
                && String.join("\n",gallery).equals(observed.getOrDefault("gallery",""));
    }
    private boolean matches(Target t,String id,Map<String,String> d,Map<String,String> o) {
        return switch (t.kind()) {
            case CREATE_DRAFT -> "DRAFT".equals(o.get("status")) && id.equals(o.get("operationId"))
                    && Objects.equals(d.get("variants"),o.get("variants"))
                    && imageMatches(t,id,d,o) && same(d,o,"title","description","sellerSku","category","currency","amount","kilograms");
            case PRICE -> "ACTIVATE".equals(o.get("status")) && same(d,o,"sellerSku","currency","amount");
            case AD_BUDGET -> "BUDGET_MODE_DAY".equals(o.get("budgetMode")) && same(d,o,"currency","amount");
            case PUBLISH -> "ACTIVATE".equals(o.get("status")) && same(d,o,"sellerSku","title","description");
            case PURCHASE -> "ACCEPTED".equals(o.get("status")) && id.equals(o.get("operationId"))
                    && d.get("sellerSku").equals(o.get("sku")) && same(d,o,"quantity","unitPrice","currency","total","supplier");
        };
    }
    private boolean same(Map<String,String> a,Map<String,String> b,String... keys) {
        return Arrays.stream(keys).allMatch(k->a.containsKey(k) && a.get(k).equals(b.get(k)));
    }
    private boolean rejectedListing(Target t,Map<String,String> desired,Map<String,String> observed) {
        return t.kind()==Kind.PUBLISH && "FAILED".equals(observed.get("status")) && same(desired,observed,"sellerSku","title","description");
    }
    void review(Context c,String id,Outcome effect) {
        access(c,true,()->{
            var r=checked(c,id); version(r,effect.version);
            if (!"CONFIRMED".equals(r.get("state"))) throw conflict("接收方确认后方可记录经营效果");
            ZoneId zone=ZoneId.of((String)s.one("select time_zone from shop where tenant=? and id=?",c.tenant,c.shop).get("time_zone"));
            if (effect.observedOn.isBefore(((Timestamp)r.get("changed_at")).toInstant().atZone(zone).toLocalDate()) ||
                    effect.observedOn.isAfter(LocalDate.now(zone))) throw bad("复盘日期须在确认日至店铺今天之间");
            change(c,r,"REVIEWED",effect.finding.strip(),Map.of("source",effect.source.strip(),"observedOn",effect.observedOn));
            return null;
        });
    }
    private void change(Context c,Map<String,Object> r,String next,String note,Object evidence) {
        int v=((Number)r.get("revision")).intValue()+1;
        String id=(String)r.get("id");
        try {
            s.db.update("update merchant_action set state=?,revision=?,active_resource=?,changed_at=current_timestamp(6),verify_at=null where tenant=? and id=?",
                    next,v,HOLD.contains(next)?resource(target(r)):null,c.tenant,id);
        } catch (DuplicateKeyException e) { throw conflict("同一账号的目标对象已有待完成操作，请先处理原单"); }
        if ("SUBMITTED".equals(next) && !"DOCUMENT".equals(r.get("source_mode"))) postpone(c,id);
        append(c,id,v,next,note,evidence);
    }
    private void postpone(Context c,String id) {
        s.db.update("update merchant_action set verify_at=timestampadd(minute,5,current_timestamp(6)) where tenant=? and id=?",c.tenant,id);
    }
    private void append(Context c,String id,int version,String state,String note,Object evidence) {
        s.db.update("insert into merchant_action_event(tenant,action_id,revision,state,actor,note,evidence) values(?,?,?,?,?,?,?)",
                c.tenant,id,version,state,c.actor,note,s.encode(evidence));
    }
    @Scheduled(fixedDelayString="${ecom.actions.tick-ms:5000}",initialDelayString="${ecom.initial-delay-ms:1500}")
    void tick() {
        var due=s.db.queryForList("""
                select tenant,shop_id,id,approver from merchant_action where
                (state in ('PENDING','APPROVED') and expires_at<=current_timestamp(6)) or
                (state='SENDING' and changed_at<timestampadd(minute,-2,current_timestamp(6))) or
                (state='SUBMITTED' and verify_at<=current_timestamp(6)) order by seq limit 32""");
        for (var item:due) {
            var c=new Context((String)item.get("tenant"),(String)item.get("shop_id"),"系统");
            String id=(String)item.get("id");
            boolean check=s.scoped(c.tenant,()->{
                s.lockWorkspace(c.tenant); var r=row(c,id); String state=(String)r.get("state");
                if (Set.of("PENDING","APPROVED").contains(state) && expired(r)) change(c,r,"EXPIRED","审批超时",Map.of());
                if (state.equals("SENDING") && ((Timestamp)r.get("changed_at")).toInstant().isBefore(Instant.now().minusSeconds(120)))
                    change(c,r,"UNCERTAIN","提交期间中断，等待接收方核验",Map.of());
                if (state.equals("SUBMITTED") && !"DOCUMENT".equals(r.get("source_mode"))) {
                    if (!stillAuthorized(c,r)) change(c,r,"UNCERTAIN","授权已变化，需人工核验",Map.of());
                    else { postpone(c,id); return true; }
                }
                return false;
            });
            if (check) try { verify(new Context(c.tenant,c.shop,(String)item.get("approver")),id,"系统"); }
            catch (ResponseStatusException ignored) { /* Authority or state changed after scheduling. */ }
        }
    }
    private Map<String,String> documentFields(Map<String,Object> r) {
        var d=s.decode(r.get("proposed"),STRINGS);
        Map<String,String> fields=new LinkedHashMap<>();
        fields.put("action_id",(String)r.get("id"));
        fields.put("account",(String)r.get("account_id"));
        fields.put("object_id",(String)r.get("object_id"));
        fields.put("kind",(String)r.get("kind"));
        fields.put("sku_id",(String)r.get("sku_id"));
        for (String k:List.of("supplier","sellerSku","quantity","unitPrice","currency","total","amount"))
            fields.put(k,d.getOrDefault(k,""));
        return fields;
    }
    String export(Context c,String id,boolean receipt) {
        return access(c,false,()->{
            var r=checked(c,id);
            if (!Set.of("SUBMITTED","UNCERTAIN","CONFIRMED","REVIEWED","NO_EFFECT").contains(r.get("state"))) throw conflict("提交或签发后可下载单据");
            if (!receipt && !"PURCHASE".equals(r.get("kind"))) throw bad("仅采购操作可下载采购单");
            var fields=documentFields(r);
            if (receipt) { fields.put("outcome",""); fields.put("reference",""); }
            else { fields.put("approved_by",(String)r.get("approver"));fields.put("quote_batch",s.decode(r.get("proposed"),STRINGS).get("quoteBatch")); }
            return ActionReceipt.print(fields);
        });
    }
    void receipt(Context c,String id,int expected,ActionReceipt.File file) {
        var r=access(c,true,()->{
            admin(c); var a=checked(c,id); version(a,expected);
            if (!Set.of("SUBMITTED","UNCERTAIN").contains(a.get("state"))) throw conflict("该操作当前无需人工核验");
            return a;
        });
        var fields=documentFields(r);
        var input=file.row();
        for (var entry:fields.entrySet()) {
            String k=entry.getKey(), v=entry.getValue(), given=input.get(k);
            if (Set.of("unitPrice","total","amount").contains(k) && given!=null && !given.isBlank()) given=money(given);
            if (!v.equals(given) && !ActionReceipt.cell(v).equals(given)) throw bad("回执与批准的操作不一致："+k);
        }
        String outcome=input.get("outcome"), reference=input.get("reference");
        if (!Set.of("CONFIRMED","NO_EFFECT").contains(Objects.toString(outcome,"")) || reference==null || reference.isBlank() || reference.length()>180)
            throw bad("回执需要明确结果和接收方凭证编号");
        var t=target(r);
        Map<String,Object> evidence=new LinkedHashMap<>();
        evidence.put("reference",reference); evidence.put("filename",file.name()); evidence.put("digest",TikTokShop.digest(file.text()));
        evidence.put("csv",file.text());
        if (t.mode()!=Mode.DOCUMENT) {
            Observation observed;
            if (t.kind()==Kind.CREATE_DRAFT) {
                if (!"CONFIRMED".equals(outcome) || !reference.matches("[0-9]{1,40}"))
                    throw bad("建稿回执须填写 CONFIRMED 和已生成的平台商品编号");
                if (r.get("submit_ref") instanceof String known && !known.startsWith(reference+":"))
                    throw conflict("与平台已返回的商品编号不一致");
                try { observed=gateway.readDraft(t,reference,s.decode(r.get("proposed"),STRINGS)); }
                catch (RuntimeException invalid) { throw conflict("未能核实平台草稿，保留待核验"); }
            } else observed=read(t);
            var d=s.decode(r.get("proposed"),STRINGS);
            boolean consistent=outcome.equals("CONFIRMED")?matches(t,id,d,observed.values()):
                    rejectedListing(t,d,observed.values()) || s.decode(r.get("before_data"),SNAPSHOT).values().equals(observed.values());
            if (!consistent) throw conflict("独立读取的接收方状态与回执不一致，保留待核验");
            evidence.put("readback",observed);
        }
        access(c,true,()->{
            admin(c); var current=checked(c,id); version(current,expected);
            if (t.kind()==Kind.CREATE_DRAFT && !stillAuthorized(c,current)) throw conflict("授权已变更，无法登记");
            change(c,current,outcome,"管理员核对接收方凭据 "+reference,evidence); return null;
        });
    }
}
