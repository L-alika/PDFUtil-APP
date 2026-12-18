package com.pdfutil.pdf.controller;

import com.pdfutil.common.core.domain.AjaxResult;
import com.pdfutil.common.utils.LicenseUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 设备授权控制器 - 离线授权码模式
 *
 * 授权流程：
 * 1. 用户获取MAC地址
 * 2. 管理员根据MAC生成授权码
 * 3. 用户输入授权码激活
 *
 * @author Alika
 * @date 2025-03-04
 */
@RestController
@RequestMapping("/api/license")
// 仅允许本机来源跨域：Electron 授权页为 file://（Origin 为 "null"），
// Vue 开发代理为 localhost。生成/解绑接口另由 LocalAccessInterceptor 保护。
@CrossOrigin(origins = {"null"},
        originPatterns = {"http://localhost:*", "http://127.0.0.1:*", "https://localhost:*", "https://127.0.0.1:*"},
        allowedHeaders = {"Content-Type", "X-PDFUtil-Token", "X-Admin-Key"})
public class LicenseController {

    private static final Logger log = LoggerFactory.getLogger(LicenseController.class);

    /**
     * 获取授权文件存储路径
     */
    private String getLicenseDir() {
        String configPath = System.getProperty("user.home") + "/.pdfutil/license";
        File dir = new File(configPath);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return configPath;
    }

    /**
     * 获取本机MAC地址列表
     */
    @GetMapping("/mac-addresses")
    public AjaxResult getMacAddresses() {
        try {
            List<String> macs = LicenseUtils.getMacAddresses();
            String primaryMac = LicenseUtils.getPrimaryMacAddress();

            Map<String, Object> result = new HashMap<>();
            result.put("macAddresses", macs);
            result.put("primaryMac", primaryMac);
            result.put("suggestMac", primaryMac); // 建议使用的MAC地址

            return AjaxResult.success(result);
        } catch (Exception e) {
            log.error("获取MAC地址失败", e);
            return AjaxResult.error("获取MAC地址失败: " + e.getMessage());
        }
    }

    /**
     * 使用授权码激活设备
     */
    @PostMapping("/activate")
    public AjaxResult activateDevice(@RequestBody Map<String, String> params) {
        String licenseCode = params.get("licenseCode");

        if (licenseCode == null || licenseCode.trim().isEmpty()) {
            return AjaxResult.error("授权码不能为空");
        }

        try {
            // 验证授权码
            LicenseUtils.LicenseResult result = LicenseUtils.validateLicenseCode(licenseCode.trim());

            if (!result.isValid()) {
                return AjaxResult.error(result.getMessage());
            }

            // 保存授权码到文件
            String licenseDir = getLicenseDir();
            boolean saved = LicenseUtils.saveLicense(licenseDir, licenseCode.trim());

            if (!saved) {
                return AjaxResult.error("激活失败：无法保存授权信息");
            }

            // 返回授权信息
            Map<String, Object> data = new HashMap<>();
            data.put("message", "设备激活成功");
            data.put("macAddress", result.getLicenseInfo().getMacAddress());
            data.put("expireDate", result.getLicenseInfo().getExpireDateString());

            log.info("设备激活成功，MAC: {}", result.getLicenseInfo().getMacAddress());
            return AjaxResult.success(data);

        } catch (Exception e) {
            log.error("激活设备失败", e);
            return AjaxResult.error("激活失败: " + e.getMessage());
        }
    }

    /**
     * 验证当前授权状态
     */
    @GetMapping("/validate")
    public AjaxResult validateLicense() {
        try {
            String licenseDir = getLicenseDir();
            LicenseUtils.LicenseResult result = LicenseUtils.validateLicense(licenseDir);

            Map<String, Object> data = new HashMap<>();
            data.put("valid", result.isValid());
            data.put("message", result.getMessage());

            if (result.isValid() && result.getLicenseInfo() != null) {
                data.put("macAddress", result.getLicenseInfo().getMacAddress());
                data.put("expireDate", result.getLicenseInfo().getExpireDateString());
                data.put("licenseVersion", result.getLicenseInfo().getVersion());
                data.put("legacy", result.getLicenseInfo().getVersion() < 2);
            } else {
                // 未授权时返回当前MAC地址
                data.put("currentMac", LicenseUtils.getPrimaryMacAddress());
                data.put("allMacs", LicenseUtils.getMacAddresses());
            }

            return AjaxResult.success(data);

        } catch (Exception e) {
            log.error("验证授权失败", e);
            return AjaxResult.error("验证失败: " + e.getMessage());
        }
    }

    /**
     * 获取授权状态（简化接口）
     */
    @GetMapping("/status")
    public AjaxResult getLicenseStatus() {
        String licenseDir = getLicenseDir();
        boolean licensed = LicenseUtils.isLicensed(licenseDir);

        Map<String, Object> result = new HashMap<>();
        result.put("licensed", licensed);

        if (!licensed) {
            result.put("needActivate", true);
            result.put("currentMac", LicenseUtils.getPrimaryMacAddress());
        }

        return AjaxResult.success(result);
    }

    /**
     * 生成授权码（管理员接口）
     *
     * fail-closed：未配置管理员密钥（系统属性 pdfutil.admin.key 或
     * 环境变量 PDFUTIL_ADMIN_KEY）时直接拒绝生成，不再默认放行。
     * 管理员密钥优先从 X-Admin-Key 请求头读取，兼容请求体 adminKey 字段。
     * 本接口同时受 LocalAccessInterceptor 的 token/回环访问控制保护。
     */
    @PostMapping("/generate")
    public AjaxResult generateLicenseCode(@RequestBody Map<String, Object> params,
                                          @RequestHeader(value = "X-Admin-Key", required = false) String adminKeyHeader) {
        String macAddress = params.get("macAddress") instanceof String ? (String) params.get("macAddress") : null;
        int expireDays;
        try {
            Object d = params.getOrDefault("expireDays", 0);
            expireDays = d instanceof Number ? ((Number) d).intValue() : Integer.parseInt(String.valueOf(d));
        } catch (Exception e) {
            return AjaxResult.error("授权有效期不正确");
        }
        if (expireDays < 0) {
            return AjaxResult.error("授权有效期不能为负数（0表示永久）");
        }
        String adminKey = adminKeyHeader != null ? adminKeyHeader : (String) params.get("adminKey");

        if (macAddress == null || macAddress.trim().isEmpty()) {
            return AjaxResult.error("MAC地址不能为空");
        }

        String configuredAdminKey = System.getProperty("pdfutil.admin.key", System.getenv("PDFUTIL_ADMIN_KEY"));
        if (configuredAdminKey == null || configuredAdminKey.trim().isEmpty()) {
            log.warn("拒绝生成授权码：未配置管理员密钥（PDFUTIL_ADMIN_KEY），接口已禁用");
            return AjaxResult.error("授权码生成接口未启用：请先配置管理员密钥 PDFUTIL_ADMIN_KEY");
        }
        if (adminKey == null || !constantTimeEquals(configuredAdminKey.trim(), adminKey.trim())) {
            return AjaxResult.error("无权限生成授权码：管理员密钥错误");
        }

        try {
            // 生成授权码
            String licenseCode = LicenseUtils.generateLicenseCode(macAddress.trim(), expireDays);

            Map<String, Object> data = new HashMap<>();
            data.put("licenseCode", licenseCode);
            data.put("macAddress", macAddress.trim().toUpperCase());
            data.put("expireDays", expireDays);
            data.put("expireDate", expireDays > 0 ?
                new java.text.SimpleDateFormat("yyyy-MM-dd").format(
                    new java.util.Date(System.currentTimeMillis() + expireDays * 24L * 60 * 60 * 1000))
                : "永久授权");

            log.info("生成授权码成功，MAC: {}", macAddress);
            return AjaxResult.success(data);

        } catch (IllegalStateException e) {
            return AjaxResult.error(e.getMessage());
        } catch (Exception e) {
            log.error("生成授权码失败", e);
            return AjaxResult.error("生成授权码失败，请检查签发私钥配置");
        }
    }

    /**
     * 删除授权（解绑设备）
     */
    @DeleteMapping("/unbind")
    public AjaxResult unbindDevice() {
        try {
            String licenseDir = getLicenseDir();
            File licenseFile = new File(licenseDir, "license.dat");

            if (licenseFile.exists()) {
                boolean deleted = licenseFile.delete();
                if (deleted) {
                    log.info("设备已解绑");
                    return AjaxResult.success("设备已解绑");
                } else {
                    return AjaxResult.error("解绑失败：无法删除授权文件");
                }
            } else {
                return AjaxResult.success("设备未绑定");
            }

        } catch (Exception e) {
            log.error("解绑失败", e);
            return AjaxResult.error("解绑失败: " + e.getMessage());
        }
    }

    private boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}
