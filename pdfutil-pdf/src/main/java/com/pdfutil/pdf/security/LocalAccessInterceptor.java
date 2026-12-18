package com.pdfutil.pdf.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 本机访问控制拦截器
 *
 * 文档管理与授权码生成/解绑接口没有登录体系（桌面单机应用，Shiro 已禁用），
 * 因此用两层防护替代：
 * 1. 配置了 pdfutil.security.local-token（环境变量 PDFUTIL_LOCAL_TOKEN）时，
 *    请求必须携带匹配的 X-PDFUtil-Token 请求头或 PDFUTIL_TOKEN cookie。
 *    Electron 启动后端时会自动生成随机 token 并注入，前端/桌面端自动携带；
 *    服务器部署时应设置该环境变量，并把 token 分发给可信使用者。
 * 2. 未配置 token 时，仅允许本机回环地址访问，且拒绝跨站来源请求
 *    （防止局域网其他设备、以及用户浏览器中任意网页跨域调用本机后端）。
 *    此时若把 server.address 改为对外监听，远程请求会被本拦截器拒绝，
 *    必须先配置 token 才能对外提供服务（fail-closed）。
 *
 * 注意：token 是共享密钥而非用户身份，operator/deptId 等参数仍只是记录字段，
 * 不能作为权限隔离依据；真正的多用户隔离需要接入登录体系后另行实现。
 *
 * @author Alika
 */
@Component
public class LocalAccessInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(LocalAccessInterceptor.class);

    public static final String TOKEN_HEADER = "X-PDFUtil-Token";
    public static final String TOKEN_COOKIE = "PDFUTIL_TOKEN";

    @Value("${pdfutil.security.local-token:}")
    private String configuredToken;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        // CORS 预检请求不携带自定义头，交给 Spring CORS 处理（已收紧为本机来源）
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        String token = configuredToken != null ? configuredToken.trim() : "";
        if (!token.isEmpty()) {
            if (tokenMatches(token, request.getHeader(TOKEN_HEADER))
                    || tokenMatches(token, cookieValue(request, TOKEN_COOKIE))) {
                return true;
            }
            log.warn("拒绝未携带有效本机令牌的请求: {} {}", request.getMethod(), request.getRequestURI());
            return deny(response, "未授权：缺少或无效的访问令牌");
        }

        // 未配置 token：仅本机回环 + 非跨站来源
        if (!isLoopback(request.getRemoteAddr())) {
            log.warn("拒绝非本机请求（未配置 PDFUTIL_LOCAL_TOKEN）: {} {} from {}",
                    request.getMethod(), request.getRequestURI(), request.getRemoteAddr());
            return deny(response, "未授权：远程访问需先配置 PDFUTIL_LOCAL_TOKEN");
        }
        if (isCrossSite(request)) {
            log.warn("拒绝跨站请求: {} {} Origin={}",
                    request.getMethod(), request.getRequestURI(), request.getHeader("Origin"));
            return deny(response, "未授权：跨站请求被拒绝");
        }
        return true;
    }

    private boolean deny(HttpServletResponse response, String message) throws Exception {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":401,\"msg\":\"" + message + "\"}");
        return false;
    }

    private boolean tokenMatches(String expected, String actual) {
        if (actual == null || actual.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.trim().getBytes(StandardCharsets.UTF_8));
    }

    private String cookieValue(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName())) {
                // 前端写入 cookie 时用 encodeURIComponent 编码，
                // token 含 +、/、= 等字符时须先解码再与配置值比较
                String value = cookie.getValue();
                if (value == null) {
                    return null;
                }
                try {
                    return URLDecoder.decode(value, StandardCharsets.UTF_8.name());
                } catch (Exception e) {
                    return value;
                }
            }
        }
        return null;
    }

    private boolean isLoopback(String remoteAddr) {
        if (remoteAddr == null) {
            return false;
        }
        try {
            return InetAddress.getByName(remoteAddr).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 判断是否为跨站来源请求。
     * Sec-Fetch-Site=cross-site 直接拒绝；Origin 存在时，其主机必须是回环地址
     * 或与 Host 头一致（同源部署）。file:// 页面的 Origin 为 "null"，视为跨站，
     * 桌面端应通过 token 访问受保护接口。
     */
    private boolean isCrossSite(HttpServletRequest request) {
        String fetchSite = request.getHeader("Sec-Fetch-Site");
        if ("cross-site".equalsIgnoreCase(fetchSite)) {
            return true;
        }
        String origin = request.getHeader("Origin");
        if (origin == null || origin.isEmpty()) {
            return false;
        }
        if ("null".equals(origin)) {
            return true;
        }
        try {
            URI uri = URI.create(origin);
            String host = uri.getHost();
            if (host == null) {
                return true;
            }
            if (isLoopbackHost(host)) {
                return false;
            }
            String hostHeader = request.getHeader("Host");
            return hostHeader == null || !host.equalsIgnoreCase(stripPort(hostHeader));
        } catch (Exception e) {
            return true;
        }
    }

    private boolean isLoopbackHost(String host) {
        return "localhost".equalsIgnoreCase(host) || isLoopback(host);
    }

    private String stripPort(String hostHeader) {
        String host = hostHeader.trim();
        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            return end > 0 ? host.substring(1, end) : host;
        }
        int colon = host.lastIndexOf(':');
        return colon > 0 ? host.substring(0, colon) : host;
    }
}
