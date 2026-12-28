package cn.ecom.pilot;

import com.anji.captcha.service.CaptchaCacheService;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.TimeUnit;

/**
 * 基于 Redis 实现验证码的存储
 *
 * @author 星语
 */
public class RedisCaptchaServiceImpl implements CaptchaCacheService {

    private final StringRedisTemplate stringRedisTemplate;

    RedisCaptchaServiceImpl(StringRedisTemplate redis) { this.stringRedisTemplate=redis; }

    private String scoped(String key) {
        return "ecom:captcha:"+TenantContextHolder.getRequiredTenantId()+":"+key;
    }

    @Override
    public String type() {
        return "redis";
    }

    @Override
    public void set(String key, String value, long expiresInSeconds) {
        stringRedisTemplate.opsForValue().set(scoped(key), value, expiresInSeconds, TimeUnit.SECONDS);
    }

    @Override
    public boolean exists(String key) {
        return stringRedisTemplate.hasKey(scoped(key));
    }

    @Override
    public void delete(String key) {
        stringRedisTemplate.delete(scoped(key));
    }

    @Override
    public String get(String key) {
        return stringRedisTemplate.opsForValue().get(scoped(key));
    }

    @Override
    public Long increment(String key, long val) {
        return stringRedisTemplate.opsForValue().increment(scoped(key),val);
    }

}
