package cn.ecom.pilot;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/**
 * Port of mes-ai OAuth2TokenServiceImpl. One pair per tenant, user and client type.
 * MySQL stores digests only. The desktop proof is stable across access-token refresh.
 */
@Service
class OAuth2TokenService {
    record AuthLoginRespVO(long userId,String accessToken,String refreshToken,long expiresTime) {
        @Override public String toString() { return "userId="+userId; }
    }
    private final Store s;
    private final SellerLogin desktop;
    private final StringRedisTemplate cache;
    private final boolean enableCache;
    private final long accessSeconds, refreshSeconds;
    private static final String PREFIX="ecom:system:oauth2:access-token:";
    OAuth2TokenService(Store s,SellerLogin desktop,StringRedisTemplate cache,
                       @Value("${ecom.auth.cache:true}") boolean enableCache,
                       @Value("${ecom.auth.access-seconds:1800}") long accessSeconds,
                       @Value("${ecom.auth.refresh-seconds:2592000}") long refreshSeconds) {
        if (accessSeconds<=0 || refreshSeconds<accessSeconds)
            throw new IllegalArgumentException("刷新令牌有效期必须不小于访问令牌有效期");
        this.s=s; this.desktop=desktop; this.cache=cache; this.enableCache=enableCache;
        this.accessSeconds=accessSeconds; this.refreshSeconds=refreshSeconds;
    }
    static String generateToken() { return UUID.randomUUID().toString().replace("-",""); }
    static String hash(String value) { return TikTokShop.digest(value); }
    private void afterCommit(Runnable write) {
        if (!enableCache) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                try { write.run(); } catch (DataAccessException ignored) { /* SQL is authoritative. */ }
            }
        });
    }
    private void cache(String hash,LoginUser user,long seconds) {
        if (enableCache && seconds>0) {
            try { cache.opsForValue().set(PREFIX+hash,s.encode(user),Duration.ofSeconds(seconds)); }
            catch (DataAccessException ignored) { /* Rebuild on next lookup. */ }
        }
    }
    private LoginUser cached(String hash) {
        if (!enableCache) return null;
        try {
            String value=cache.opsForValue().get(PREFIX+hash);
            return value==null?null:s.json.readValue(value,LoginUser.class);
        } catch (DataAccessException | java.io.IOException ignored) { return null; }
    }
    private static final String IDENTITY="""
        select u.id,u.username,o.tenant_id,t.workspace_id,m.role,o.client_type,o.session_hash,o.expires_time
        from system_oauth2_session o join system_users u on u.tenant_id=o.tenant_id and u.id=o.user_id
        join system_tenant t on t.id=o.tenant_id left join membership m on m.tenant=t.workspace_id and m.login=u.username and m.active
        where o.access_hash=? and o.expires_time>current_timestamp(6) and u.status=0 and not u.deleted
        """;
    LoginUser checkAccessToken(String token) {
        if (token==null || !token.matches("[a-f0-9]{32}")) return null;
        String digest=hash(token);
        var hit=cached(digest);
        // Never let a stale cache entry revive an evicted or superseded login.
        if (hit!=null && liveAccess(hit,digest)) return hit;
        var rows=s.db.queryForList(IDENTITY,digest);
        if (rows.isEmpty()) return null;
        var row=rows.getFirst();
        String workspace=(String)row.get("workspace_id");
        var user=new LoginUser(((Number)row.get("id")).longValue(),((Number)row.get("tenant_id")).longValue(),
                workspace,(String)row.get("username"),workspace==null?"PLATFORM":(String)row.get("role"),
                ((Number)row.get("client_type")).intValue(),(String)row.get("session_hash"));
        if (user.role()==null) return null;
        cache(digest,user,Duration.between(Instant.now(),((Timestamp)row.get("expires_time")).toInstant()).getSeconds());
        return user;
    }
    private boolean liveAccess(LoginUser user,String digest) {
        return Boolean.TRUE.equals(s.db.queryForObject("""
            select exists(select 1 from system_oauth2_session where tenant_id=? and user_id=? and client_type=?
                and session_hash=? and access_hash=? and expires_time>current_timestamp(6))
            """,Boolean.class,user.tenantId(),user.id(),user.clientType(),user.sessionHash(),digest));
    }
    private void remove(Map<String,Object> row) {
        String session=(String)row.get("session_hash"),access=(String)row.get("access_hash");
        s.db.update("delete from system_oauth2_session where session_hash=?",session);
        s.db.update("update browser_ticket set expires_at=current_timestamp(6) where session_hash=?",session);
        desktop.revoke(session);
        afterCommit(()->cache.delete(PREFIX+access));
    }
    void revokeUser(long tenant,long user) {
        s.db.queryForList("select * from system_oauth2_session where tenant_id=? and user_id=? for update",tenant,user)
                .forEach(this::remove);
    }
    void revokeTenant(long tenant) {
        s.db.queryForList("select * from system_oauth2_session where tenant_id=? for update",tenant).forEach(this::remove);
    }
    void logout(LoginUser user) {
        s.db.queryForList("select * from system_oauth2_session where tenant_id=? and session_hash=? for update",
                user.tenantId(),user.sessionHash()).forEach(this::remove);
    }
    AuthLoginRespVO createAccessToken(LoginUser user) {
        s.db.queryForList("select * from system_oauth2_session where tenant_id=? and user_id=? and client_type=? for update",
                user.tenantId(),user.id(),user.clientType()).forEach(this::remove);
        String access=generateToken(), refresh=generateToken(), digest=hash(access);
        Instant now=Instant.now(),expires=now.plusSeconds(accessSeconds);
        s.db.update("""
            insert into system_oauth2_session(tenant_id,user_id,client_type,session_hash,access_hash,refresh_hash,
                expires_time,refresh_expires_time) values(?,?,?,?,?,?,?,?)
            """,user.tenantId(),user.id(),user.clientType(),user.sessionHash(),digest,hash(refresh),
                Timestamp.from(expires),Timestamp.from(now.plusSeconds(refreshSeconds)));
        afterCommit(()->cache(digest,user,accessSeconds));
        return new AuthLoginRespVO(user.id(),access,refresh,expires.toEpochMilli());
    }
    AuthResult refreshAccessToken(TenantService.Tenant tenant,int client,String refresh) {
        var rows=s.db.queryForList("""
            select * from system_oauth2_session where tenant_id=? and refresh_hash=? and client_type=? for update
            """,tenant.id(),hash(refresh),client);
        if (rows.isEmpty()) return AuthResult.failure(AuthResult.KICKED,"您的账号已在其他设备登录或已退出");
        var row=rows.getFirst();
        Instant limit=((Timestamp)row.get("refresh_expires_time")).toInstant();
        if (!limit.isAfter(Instant.now())) {
            remove(row);
            return AuthResult.failure(401,"刷新令牌已过期");
        }
        long user=((Number)row.get("user_id")).longValue();
        if (!tenant.platform() && s.db.queryForList("""
            select 1 from system_users u join membership m on m.login=u.username
            where u.tenant_id=? and u.id=? and m.tenant=? and m.active
            """,tenant.id(),user,tenant.workspace()).isEmpty()) {
            remove(row);
            return AuthResult.failure(AuthResult.DISABLED,"账号已停用");
        }
        String access=generateToken(), old=(String)row.get("access_hash");
        Instant expires=Instant.ofEpochMilli(Math.min(limit.toEpochMilli(),Instant.now().plusSeconds(accessSeconds).toEpochMilli()));
        s.db.update("update system_oauth2_session set access_hash=?,expires_time=? where session_hash=?",
                hash(access),Timestamp.from(expires),row.get("session_hash"));
        afterCommit(()->cache.delete(PREFIX+old));
        return AuthResult.success(new AuthLoginRespVO(user,access,refresh,expires.toEpochMilli()));
    }
}
