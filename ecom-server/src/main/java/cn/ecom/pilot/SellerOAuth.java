package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

import static cn.ecom.pilot.Store.conflict;
import static cn.ecom.pilot.TikTokShop.digest;

/** The browser receives a public authorization URL only. Keys never leave the server. */
@Component
class SellerOAuth {
    private final Store s;
    private final Path directory;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private static final SecureRandom RANDOM=new SecureRandom();
    private static final Set<String> LANGUAGES=Set.of(Locale.getISOLanguages());
    record Profile(String tenant,String shop,String market,String remote,String fingerprint,JsonNode settings) {
        @Override public String toString() { return shop; }
        boolean demo() { return settings==null; }
        String field(String key) { return settings.path(key).asText(); }
        String locale() {
            return !demo() && settings.has("locale")?field("locale"):SellerLogin.locale(market);
        }
        String start(String nonce) {
            if (demo()) return "https://seller-demo.invalid/login?state="+nonce;
            String host=market.equals("US")?"services.us.tiktokshop.com":"services.tiktokshop.com";
            return "https://"+host+"/open/authorize?service_id="+field("serviceId")+"&state="+nonce;
        }
        String callback() { return demo()?"https://seller-demo.invalid/callback":field("redirectUri"); }
        TikTokShop.Account account(String token) {
            return new TikTokShop.Account(remote,field("appKey"),field("appSecret"),token,
                    URI.create("https://open-api.tiktokglobalshop.com"),false);
        }
    }
    record Grant(TikTokShop.Account account,Instant expires) {}
    SellerOAuth(Store s,@Value("${ecom.tiktok.accounts:.local/tiktok}") String accounts) {
        this.s=s; directory=Path.of(accounts);
    }
    boolean configured(String tenant,String shop) {
        return tenant.matches("[a-zA-Z0-9_-]{1,64}") && shop.matches("[a-zA-Z0-9_-]{1,64}")
                && Files.isRegularFile(directory.resolve(tenant).resolve(shop+".login.json"));
    }
    Profile profile(String tenant,String shop,String market,String mode,TikTokShop api) {
        if ("DEMO".equals(mode) && api.modes(tenant,shop).contains("DEMO")) {
            String remote=api.account(tenant,shop,market,mode).remoteId();
            return new Profile(tenant,shop,market,remote,digest(remote+"/"+market),null);
        }
        if (!"LIVE".equals(mode)) throw conflict("当前环境未启用该登录方式");
        return live(tenant,shop,market);
    }
    Profile live(String tenant,String shop,String market) {
        if (!configured(tenant,shop)) throw conflict("请先在服务端配置本店铺的登录授权");
        try {
            String file=Files.readString(directory.resolve(tenant).resolve(shop+".login.json"));
            var data=s.json.readTree(file);
            for (String field:List.of("appKey","appSecret","shopId","openId","serviceId","redirectUri","encryptionKey"))
                if (!data.path(field).isTextual() || data.path(field).asText().isBlank() || data.path(field).asText().length()>2048)
                    throw new IllegalArgumentException();
            if (data.has("locale")) {
                String tag=data.path("locale").asText("");
                if (!tag.matches("[a-z]{2}-[A-Z]{2}") || !tag.substring(3).equals(market) || !LANGUAGES.contains(tag.substring(0,2)))
                    throw new IllegalArgumentException();
            }
            var callback=URI.create(data.path("redirectUri").asText());
            if (!"https".equals(callback.getScheme()) || callback.getHost()==null || callback.getUserInfo()!=null
                    || callback.getRawQuery()!=null || callback.getFragment()!=null || callback.getPath().isEmpty()
                    || !data.path("serviceId").asText().matches("[A-Za-z0-9_-]{1,200}")
                    || !data.path("shopId").asText().matches("[A-Za-z0-9_-]{1,80}")
                    || !market.equals(data.path("market").asText())
                    || Base64.getDecoder().decode(data.path("encryptionKey").asText()).length!=32)
                throw new IllegalArgumentException();
            return new Profile(tenant,shop,market,data.path("shopId").asText(),digest(file),data);
        } catch (Exception invalid) { throw conflict("登录授权配置无效，请核对站点、桌面语言、回调地址、账号和密钥"); }
    }
    Grant exchange(Profile p,String code,TikTokShop api) throws Exception {
        if (p.demo()) {
            if (!code.equals("demo-"+p.remote)) throw conflict("演示授权不匹配");
            return new Grant(api.account(p.tenant,p.shop,p.market,"DEMO"),null);
        }
        var uri=URI.create("https://auth.tiktok-shops.com/api/v2/token/get?grant_type=authorized_code&app_key="
                +encode(p.field("appKey"))+"&app_secret="+encode(p.field("appSecret"))+"&auth_code="+encode(code));
        var request=HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        if (response.statusCode()!=200) throw conflict("授权服务不可用");
        return parse(p,s.json.readTree(response.body()));
    }
    private static String encode(String value) { return URLEncoder.encode(value,StandardCharsets.UTF_8); }
    Grant parse(Profile p,JsonNode reply) {
        var data=reply.path("data");
        String token=data.path("access_token").textValue();
        String seconds=data.path("access_token_expire_in").asText("");
        long expiry=seconds.matches("[0-9]{1,10}")?Long.parseLong(seconds):0;
        // Numeric zero and its canonical string form are accepted. Jackson's asInt also
        // coerces booleans and truncates fractional values, which must not authorize a seller.
        if (!"0".equals(reply.path("code").asText()) || !"0".equals(data.path("user_type").asText())
                || token==null || token.isBlank() || token.length()>8192 || token.chars().anyMatch(Character::isISOControl)
                || !p.field("openId").equals(data.path("open_id").textValue())
                || expiry<=Instant.now().getEpochSecond()+30 || expiry>Integer.MAX_VALUE)
            throw conflict("卖家身份或授权有效期不匹配");
        return new Grant(p.account(token),Instant.ofEpochSecond(expiry));
    }
    private Cipher cipher(Profile p,int mode,byte[] iv) throws Exception {
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode,new SecretKeySpec(Base64.getDecoder().decode(p.field("encryptionKey")),"AES"),new GCMParameterSpec(128,iv));
        cipher.updateAAD((p.tenant+"/"+p.shop+"/"+p.remote+"/"+p.market+"/"+p.fingerprint).getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
    void save(Profile p,Grant grant) {
        if (p.demo()) return;
        if (!grant.expires.isAfter(Instant.now().plusSeconds(30))) throw conflict("卖家授权即将过期，请重新登录");
        String sealed;
        try {
            byte[] iv=new byte[12]; RANDOM.nextBytes(iv);
            byte[] value=cipher(p,Cipher.ENCRYPT_MODE,iv).doFinal(grant.account.token().getBytes(StandardCharsets.UTF_8));
            sealed=Base64.getEncoder().encodeToString(iv)+"."+Base64.getEncoder().encodeToString(value);
        } catch (Exception e) { throw conflict("无法加密保存店铺授权"); }
        Timestamp expiry=Timestamp.from(grant.expires);
        if (s.db.update("update seller_grant set remote_id=?,config_hash=?,encrypted_token=?,expires_at=? where tenant=? and shop_id=?",
                p.remote,p.fingerprint,sealed,expiry,p.tenant,p.shop)==0)
            s.db.update("insert into seller_grant(tenant,shop_id,remote_id,config_hash,encrypted_token,expires_at) values(?,?,?,?,?,?)",
                    p.tenant,p.shop,p.remote,p.fingerprint,sealed,expiry);
    }
    TikTokShop.Account account(String tenant,String shop,String market) {
        try {
            var p=live(tenant,shop,market);
            String sealed=s.db.queryForObject("""
                select encrypted_token from seller_grant where tenant=? and shop_id=? and remote_id=? and config_hash=?
                and expires_at>? and encrypted_token is not null""",String.class,tenant,shop,p.remote,p.fingerprint,Timestamp.from(Instant.now().plusSeconds(30)));
            String[] parts=sealed.split("[.]");
            var decoder=Base64.getDecoder();
            var token=cipher(p,Cipher.DECRYPT_MODE,decoder.decode(parts[0])).doFinal(decoder.decode(parts[1]));
            return p.account(new String(token,StandardCharsets.UTF_8));
        } catch (Exception e) { throw new TikTokShop.Failure("登录授权不存在、已到期或配置已变更，请重新登录",false,0); }
    }
}
