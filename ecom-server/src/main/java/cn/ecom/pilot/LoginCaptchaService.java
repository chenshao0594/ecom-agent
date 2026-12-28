package cn.ecom.pilot;

import com.anji.captcha.model.vo.CaptchaVO;
import com.anji.captcha.service.CaptchaService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Server-side switch shared by login and challenge issuance. */
@Service
class LoginCaptchaService {
    private final CaptchaService service;
    private final boolean enabled;

    LoginCaptchaService(CaptchaService service,@Value("${ecom.auth.captcha-enabled:}") Boolean override,
                        @Value("${ecom.demo-password:}") String demo) {
        this.service=service;
        this.enabled=override==null?demo.isBlank():override;
    }

    boolean enabled() { return enabled; }

    boolean verify(String verification) {
        if (!enabled) return true;
        if (verification==null || verification.isBlank() || verification.length()>2048) return false;
        CaptchaVO data=new CaptchaVO();
        data.setCaptchaVerification(verification);
        return service.verification(data).isSuccess();
    }
}
