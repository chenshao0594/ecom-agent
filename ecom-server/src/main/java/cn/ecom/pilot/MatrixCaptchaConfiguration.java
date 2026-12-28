package cn.ecom.pilot;

import com.anji.captcha.model.common.Const;
import com.anji.captcha.service.CaptchaCacheService;
import com.anji.captcha.service.CaptchaService;
import com.anji.captcha.service.impl.CaptchaServiceFactory;
import com.anji.captcha.util.Base64Utils;
import com.anji.captcha.util.ImageUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.util.FileCopyUtils;

import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

/**
 * 验证码的配置类
 */
@org.springframework.context.annotation.Configuration
public class MatrixCaptchaConfiguration {

    @Bean(name = "AjCaptchaCacheService")
    @Primary
    public CaptchaCacheService captchaCacheService(StringRedisTemplate stringRedisTemplate) {
        RedisCaptchaServiceImpl service = new RedisCaptchaServiceImpl(stringRedisTemplate);
        // 手动注册到 CaptchaServiceFactory，解决 SPI 只加载了 MemImpl 导致 getCache("redis") 返回 null 的问题
        CaptchaServiceFactory.cacheService.put(service.type(), service);
        return service;
    }

    @Bean
    public CaptchaService captchaService(CaptchaCacheService captchaCacheService) {
        Properties config = new Properties();
        config.put(Const.CAPTCHA_CACHETYPE, captchaCacheService.type());
        config.put(Const.CAPTCHA_WATER_MARK, "Ecom Agent");
        config.put(Const.CAPTCHA_TYPE, "blockPuzzle");
        config.put(Const.CAPTCHA_INTERFERENCE_OPTIONS, "0");
        config.put(Const.CAPTCHA_SLIP_OFFSET, "5");
        config.put(Const.CAPTCHA_AES_STATUS, "true");
        config.put(Const.CAPTCHA_INIT_ORIGINAL, "true");
        String jigsaw = "classpath*:defaultImages/jigsaw";
        ImageUtils.cacheBootImage(
                getResourcesImagesFile(jigsaw + "/original/*.png"),
                getResourcesImagesFile(jigsaw + "/slidingBlock/*.png"),
                Map.of());
        return CaptchaServiceFactory.getInstance(config);
    }

    private static Map<String, String> getResourcesImagesFile(String path) {
        Map<String, String> images = new HashMap<>();
        ResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        try {
            for (Resource resource : resolver.getResources(path)) {
                byte[] bytes = FileCopyUtils.copyToByteArray(resource.getInputStream());
                images.put(resource.getFilename(), Base64Utils.encodeToString(bytes));
            }
        } catch (Exception ex) {
            throw new IllegalStateException("验证码资源无法加载",ex);
        }
        if (images.isEmpty()) throw new IllegalStateException("缺少验证码资源 "+path);
        return images;
    }

}
