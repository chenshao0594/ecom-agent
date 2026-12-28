package cn.ecom.pilot;

import com.anji.captcha.model.common.ResponseModel;
import com.anji.captcha.model.vo.CaptchaVO;
import com.anji.captcha.service.CaptchaService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController("adminCaptchaController")
@RequestMapping("/admin-api/system/captcha")
public class CaptchaController {

    private final CaptchaService captchaService;
    private final TenantService tenants;
    private final LoginCaptchaService loginCaptcha;

    CaptchaController(CaptchaService captchaService,TenantService tenants,LoginCaptchaService loginCaptcha) {
        this.captchaService=captchaService;
        this.tenants=tenants;
        this.loginCaptcha=loginCaptcha;
    }

    private void validate(CaptchaVO data) {
        Long id=TenantContextHolder.getTenantId();
        var tenant=id==null?null:tenants.getTenant(id);
        if (!loginCaptcha.enabled() || tenant==null || !tenant.available() || !"blockPuzzle".equals(data.getCaptchaType()))
            throw Store.bad("请先选择有效企业");
    }

    @PostMapping({"/get"})
    public ResponseModel get(@RequestBody CaptchaVO data, HttpServletRequest request) {
        validate(data);
        data.setBrowserInfo(getRemoteId(request));
        return captchaService.get(data);
    }

    @PostMapping("/check")
    public ResponseModel check(@RequestBody CaptchaVO data, HttpServletRequest request) {
        validate(data);
        data.setBrowserInfo(getRemoteId(request));
        return captchaService.check(data);
    }

    public static String getRemoteId(HttpServletRequest request) {
        return request.getRemoteAddr() + request.getHeader("user-agent");
    }

}
