package com.pdfutil.common.utils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 授权 V2（ECDSA P-256 签名码）校验。
 * 密钥对在测试内临时生成，绝不提交任何真实私钥；
 * MAC 用虚构地址（02:00:00:00:00:01 为本地管理地址段），不含真实设备信息。
 */
class LicenseUtilsTest {

    private static final String FAKE_MAC = "02-00-00-00-00-01";
    private static final String PUBLIC_KEY_PROP = "pdfutil.license.public-key";
    private static final String LEGACY_PROP = "pdfutil.license.legacy-enabled";

    private KeyPair keyPair;
    private String privateKeyBase64;
    private String originalPublicKey;
    private String originalLegacy;

    @BeforeEach
    void setUp() throws Exception {
        originalPublicKey = System.getProperty(PUBLIC_KEY_PROP);
        originalLegacy = System.getProperty(LEGACY_PROP);
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        keyPair = gen.generateKeyPair();
        privateKeyBase64 = Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded());
        System.setProperty(PUBLIC_KEY_PROP,
                Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()));
        System.clearProperty(LEGACY_PROP);
    }

    @AfterEach
    void tearDown() {
        restore(PUBLIC_KEY_PROP, originalPublicKey);
        restore(LEGACY_PROP, originalLegacy);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    /** 用测试私钥手工签任意载荷（构造过期码等 generateLicenseCode 造不出的情况）。 */
    private String signPayload(String mac, long bindDate, long expireDate, int version) throws Exception {
        String json = "{\"macAddress\":\"" + mac + "\",\"bindDate\":" + bindDate
                + ",\"expireDate\":" + expireDate + ",\"version\":" + version + "}";
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(keyPair.getPrivate());
        signer.update(payload);
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        return LicenseUtils.V2_PREFIX + enc.encodeToString(payload) + "." + enc.encodeToString(signer.sign());
    }

    @Test
    void generatedCodeBoundToCurrentDeviceValidates() {
        List<String> macs = LicenseUtils.getMacAddresses();
        Assumptions.assumeTrue(!macs.isEmpty(), "本机无可用 MAC，跳过设备绑定成功路径");
        String code = LicenseUtils.generateLicenseCode(macs.get(0), 30, privateKeyBase64);
        assertTrue(code.startsWith(LicenseUtils.V2_PREFIX));
        LicenseUtils.LicenseResult result = LicenseUtils.validateLicenseCode(code);
        assertTrue(result.isValid(), result.getMessage());
        assertEquals(2, result.getLicenseInfo().getVersion());
        assertTrue(result.getLicenseInfo().getExpireDate() > System.currentTimeMillis());
    }

    @Test
    void permanentCodeHasZeroExpireDate() throws Exception {
        List<String> macs = LicenseUtils.getMacAddresses();
        Assumptions.assumeTrue(!macs.isEmpty(), "本机无可用 MAC，跳过设备绑定成功路径");
        String code = LicenseUtils.generateLicenseCode(macs.get(0), 0, privateKeyBase64);
        LicenseUtils.LicenseResult result = LicenseUtils.validateLicenseCode(code);
        assertTrue(result.isValid(), result.getMessage());
        assertEquals(0, result.getLicenseInfo().getExpireDate());
        assertEquals("永久授权", result.getLicenseInfo().getExpireDateString());
    }

    @Test
    void validSignatureButOtherDeviceIsRejectedAsMacMismatch() {
        // 签名正确但绑定虚构 MAC：应走到 MAC 比对并报不匹配，而不是签名无效
        String code = LicenseUtils.generateLicenseCode(FAKE_MAC, 30, privateKeyBase64);
        LicenseUtils.LicenseResult result = LicenseUtils.validateLicenseCode(code);
        assertFalse(result.isValid());
        assertTrue(result.getMessage().contains("不匹配"), result.getMessage());
    }

    @Test
    void tamperedPayloadIsRejected() {
        String code = LicenseUtils.generateLicenseCode(FAKE_MAC, 30, privateKeyBase64);
        String[] parts = code.substring(LicenseUtils.V2_PREFIX.length()).split("\\.");
        char first = parts[0].charAt(0);
        String tampered = LicenseUtils.V2_PREFIX + (first == 'A' ? 'B' : 'A')
                + parts[0].substring(1) + "." + parts[1];
        LicenseUtils.LicenseResult result = LicenseUtils.validateLicenseCode(tampered);
        assertFalse(result.isValid());
        assertTrue(result.getMessage().contains("无效"), result.getMessage());
    }

    @Test
    void tamperedSignatureIsRejected() {
        String code = LicenseUtils.generateLicenseCode(FAKE_MAC, 30, privateKeyBase64);
        String[] parts = code.substring(LicenseUtils.V2_PREFIX.length()).split("\\.");
        char first = parts[1].charAt(0);
        String tampered = LicenseUtils.V2_PREFIX + parts[0] + "."
                + (first == 'A' ? 'B' : 'A') + parts[1].substring(1);
        assertFalse(LicenseUtils.validateLicenseCode(tampered).isValid());
    }

    @Test
    void codeSignedByOtherKeyIsRejected() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair other = gen.generateKeyPair();
        String code = LicenseUtils.generateLicenseCode(FAKE_MAC, 30,
                Base64.getEncoder().encodeToString(other.getPrivate().getEncoded()));
        // 校验端仍配置本测试公钥，异钥签名必须被拒
        assertFalse(LicenseUtils.validateLicenseCode(code).isValid());
    }

    @Test
    void expiredCodeIsRejected() throws Exception {
        long now = System.currentTimeMillis();
        String code = signPayload(FAKE_MAC, now - 10L * 24 * 3600 * 1000, now - 1000, 2);
        LicenseUtils.LicenseResult result = LicenseUtils.validateLicenseCode(code);
        assertFalse(result.isValid());
        assertTrue(result.getMessage().contains("过期"), result.getMessage());
    }

    @Test
    void wrongVersionPayloadIsRejected() throws Exception {
        long now = System.currentTimeMillis();
        String code = signPayload(FAKE_MAC, now, 0, 3);
        assertFalse(LicenseUtils.validateLicenseCode(code).isValid());
    }

    @ParameterizedTest(name = "畸形授权码 [{0}] 被拒")
    @ValueSource(strings = {"", " ", "V2.", "V2.abc", "V2.!!!.@@@", "not-a-license"})
    void malformedCodesAreRejected(String code) {
        assertFalse(LicenseUtils.validateLicenseCode(code).isValid());
    }

    @Test
    void nullAndOversizedCodesAreRejected() {
        assertFalse(LicenseUtils.validateLicenseCode(null).isValid());
        StringBuilder sb = new StringBuilder("V2.");
        for (int i = 0; i < 5000; i++) {
            sb.append('A');
        }
        assertFalse(LicenseUtils.validateLicenseCode(sb.toString()).isValid());
    }

    @Test
    void whitespaceInCodeIsIgnored() {
        String code = LicenseUtils.generateLicenseCode(FAKE_MAC, 30, privateKeyBase64);
        String spaced = "  " + code.substring(0, 10) + " \n" + code.substring(10) + "  ";
        LicenseUtils.LicenseResult result = LicenseUtils.validateLicenseCode(spaced);
        // 去空白后签名仍有效，最终因 MAC 不匹配被拒（而非格式无效）
        assertFalse(result.isValid());
        assertTrue(result.getMessage().contains("不匹配"), result.getMessage());
    }

    @Test
    void missingPublicKeyConfigIsReported() {
        String code = LicenseUtils.generateLicenseCode(FAKE_MAC, 30, privateKeyBase64);
        System.clearProperty(PUBLIC_KEY_PROP);
        Assumptions.assumeTrue(System.getenv("PDFUTIL_LICENSE_PUBLIC_KEY") == null,
                "环境已注入公钥，跳过未配置场景");
        LicenseUtils.LicenseResult result = LicenseUtils.validateLicenseCode(code);
        assertFalse(result.isValid());
        assertTrue(result.getMessage().contains("未配置授权公钥"), result.getMessage());
    }

    @Test
    void generateRejectsBadMacAndNegativeDays() {
        assertThrows(IllegalArgumentException.class,
                () -> LicenseUtils.generateLicenseCode("not-a-mac", 30, privateKeyBase64));
        assertThrows(IllegalArgumentException.class,
                () -> LicenseUtils.generateLicenseCode(null, 30, privateKeyBase64));
        assertThrows(IllegalArgumentException.class,
                () -> LicenseUtils.generateLicenseCode(FAKE_MAC, -1, privateKeyBase64));
    }

    @Test
    void generateNormalizesMacToUpperCaseDashes() {
        String code = LicenseUtils.generateLicenseCode("02:00:00:00:00:0a", 30, privateKeyBase64);
        String payloadPart = code.substring(LicenseUtils.V2_PREFIX.length()).split("\\.")[0];
        String json = new String(Base64.getUrlDecoder().decode(payloadPart), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"macAddress\":\"02-00-00-00-00-0A\""), json);
        assertTrue(json.contains("\"version\":2"), json);
    }

    @ParameterizedTest(name = "legacy 开关 [{0}] 关闭旧码")
    @ValueSource(strings = {"false", "FALSE", "0", "no", "off"})
    void legacySwitchOffRejectsOldCodes(String value) {
        System.setProperty(LEGACY_PROP, value);
        assertFalse(LicenseUtils.isLegacyEnabled());
        LicenseUtils.LicenseResult result = LicenseUtils.validateLicenseCode("b2xkLWNvZGU");
        assertFalse(result.isValid());
        assertTrue(result.getMessage().contains("旧版授权码已停用"), result.getMessage());
    }

    @Test
    void legacyEnabledByDefault() {
        System.clearProperty(LEGACY_PROP);
        Assumptions.assumeTrue(System.getenv("PDFUTIL_LICENSE_LEGACY_ENABLED") == null,
                "环境已注入 legacy 开关，跳过默认值断言");
        assertTrue(LicenseUtils.isLegacyEnabled());
    }
}
