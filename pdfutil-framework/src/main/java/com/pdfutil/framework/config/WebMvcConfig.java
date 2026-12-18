package com.pdfutil.framework.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web MVC配置
 * 用于桌面应用，禁用认证相关配置
 *
 * @author Alika
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    /**
     * 跨域配置
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        // 仅允许本机来源跨域：Electron 页面为 file://（Origin 为 "null"），
        // Vue 开发代理为 localhost。同源部署不需要 CORS。
        // 此前 allowedOriginPatterns("*") 会让任意网站跨域调用本机后端，
        // 并覆盖控制器上的 CORS 收紧设置，故一并收紧。
        registry.addMapping("/**")
                .allowedOrigins("null")
                .allowedOriginPatterns(
                        "http://localhost:*", "http://127.0.0.1:*",
                        "https://localhost:*", "https://127.0.0.1:*")
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("Content-Type", "Authorization", "X-PDFUtil-Token", "X-Admin-Key")
                .allowCredentials(false)
                .maxAge(3600);
    }

    /**
     * 静态资源映射
     */
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // 静态资源
        registry.addResourceHandler("/static/**")
                .addResourceLocations("classpath:/static/");
        registry.addResourceHandler("/css/**")
                .addResourceLocations("classpath:/static/css/");
        registry.addResourceHandler("/js/**")
                .addResourceLocations("classpath:/static/js/");
        registry.addResourceHandler("/img/**")
                .addResourceLocations("classpath:/static/img/");
        registry.addResourceHandler("/fonts/**")
                .addResourceLocations("classpath:/static/fonts/");
        registry.addResourceHandler("/ajax/**")
                .addResourceLocations("classpath:/static/ajax/");
    }
}