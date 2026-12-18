package com.pdfutil.pdf.security;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 本机访问控制注册
 *
 * 覆盖文档管理全部接口，以及授权码生成/解绑接口。
 * 授权状态查询/激活接口（/api/license/status、validate、mac-addresses、activate）
 * 桌面端授权页需要匿名访问，不在此拦截范围内，但已通过 CORS 收紧与
 * server.address 默认仅监听回环地址降低暴露面。
 *
 * @author Alika
 */
@Configuration
public class LocalAccessConfig implements WebMvcConfigurer {

    @Autowired
    private LocalAccessInterceptor localAccessInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(localAccessInterceptor)
                .addPathPatterns(
                        "/api/server/doc/**",
                        "/api/pdf/tasks/**",
                        "/api/license/generate",
                        "/api/license/unbind",
                        "/api/pdf/qc/**",
                        "/api/pdf/metadata/**",
                        "/api/pdf/toolbox/**",
                        "/api/pdf/watch/**",
                        "/api/pdf/table/**",
                        "/api/pdf/classify/**",
                        "/api/pdf/stats/**"
                );
    }
}
