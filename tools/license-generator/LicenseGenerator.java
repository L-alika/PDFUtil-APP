import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.Base64;
import java.util.Date;

/**
 * 格式转换工具 - 离线授权码生成器（ECDSA P-256 签名版）
 *
 * 用法:
 *   javac LicenseGenerator.java
 *   java LicenseGenerator keygen          # 首次：生成密钥对
 *   java LicenseGenerator <MAC> <天数>    # 发码，0=永久；无参数则交互输入
 *
 * 私钥保存在本目录 license-private.txt（已被 .gitignore 排除）：
 * 绝不要提交到仓库、不要发给用户、不要放进客户端安装包。私钥泄露等于
 * 任何人可伪造授权码，届时须重新生成密钥对并更新客户端公钥。
 * 公钥（license-public.txt）填入客户端配置
 * pdfutil.license.public-key / 环境变量 PDFUTIL_LICENSE_PUBLIC_KEY。
 */
public class LicenseGenerator {

    private static final Path PRIVATE_FILE = Paths.get("license-private.txt");
    private static final Path PUBLIC_FILE = Paths.get("license-public.txt");

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "keygen".equals(args[0])) {
            keygen();
            return;
        }
        String mac;
        int days;
        if (args.length >= 2) {
            mac = args[0];
            try {
                days = Integer.parseInt(args[1]);
            } catch (NumberFormatException e) {
                System.err.println("错误: 天数必须是整数（0表示永久）");
                System.exit(1);
                return;
            }
        } else {
            BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
            System.out.print("请输入设备MAC地址 (XX-XX-XX-XX-XX-XX): ");
            String macLine = reader.readLine();
            mac = macLine == null ? "" : macLine.trim();
            System.out.print("请输入授权有效期 (天数，0表示永久): ");
            String dLine = reader.readLine();
            String d = dLine == null ? "" : dLine.trim();
            days = d.isEmpty() ? 0 : Integer.parseInt(d);
        }
        if (!mac.matches("^([0-9A-Fa-f]{2}[:-]){5}([0-9A-Fa-f]{2})$")) {
            System.err.println("错误: MAC地址格式不正确");
            System.exit(1);
        }
        mac = mac.replace(":", "-").toUpperCase().trim();
        if (days < 0) {
            System.err.println("错误: 天数不能为负数（0表示永久）");
            System.exit(1);
        }
        if (!Files.exists(PRIVATE_FILE)) {
            System.err.println("未找到私钥 " + PRIVATE_FILE + "，请先运行: java LicenseGenerator keygen");
            System.exit(1);
        }
        String privateKeyBase64 = new String(Files.readAllBytes(PRIVATE_FILE), StandardCharsets.UTF_8).trim();
        long bind = System.currentTimeMillis();
        long expire = days > 0 ? bind + days * 24L * 60 * 60 * 1000 : 0;
        String json = "{\"macAddress\":\"" + mac + "\",\"bindDate\":" + bind
                + ",\"expireDate\":" + expire + ",\"version\":2}";
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        PrivateKey key = KeyFactory.getInstance("EC")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKeyBase64)));
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(key);
        signer.update(payload);
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        String code = "V2." + enc.encodeToString(payload) + "." + enc.encodeToString(signer.sign());
        System.out.println("MAC地址: " + mac);
        System.out.println("授权期限: " + (days > 0
                ? days + " 天（至 " + new SimpleDateFormat("yyyy-MM-dd").format(new Date(expire)) + "）"
                : "永久授权"));
        System.out.println("========== 授权码 (请完整复制) ==========");
        System.out.println(code);
        System.out.println("长度: " + code.length() + " 字符");
    }

    private static void keygen() throws Exception {
        if (Files.exists(PRIVATE_FILE)) {
            System.err.println("私钥已存在: " + PRIVATE_FILE.toAbsolutePath()
                    + "，拒绝覆盖。确需轮换请先备份并移走旧文件，"
                    + "且已发出的授权码将随公钥更换失效。");
            System.exit(1);
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = gen.generateKeyPair();
        Files.write(PRIVATE_FILE, Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded())
                .getBytes(StandardCharsets.UTF_8));
        try {
            Files.setPosixFilePermissions(PRIVATE_FILE,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (Exception e) {
            System.out.println("提示: 当前系统无法自动收紧私钥文件权限，请手动限制为仅本人可读。");
        }
        String pub = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        Files.write(PUBLIC_FILE, pub.getBytes(StandardCharsets.UTF_8));
        System.out.println("密钥对已生成:");
        System.out.println("  私钥: " + PRIVATE_FILE.toAbsolutePath() + "（妥善保管，绝不入库/外发）");
        System.out.println("  公钥: " + PUBLIC_FILE.toAbsolutePath());
        System.out.println("请把公钥填入客户端配置 pdfutil.license.public-key"
                + " 或环境变量 PDFUTIL_LICENSE_PUBLIC_KEY 后重新打包。");
        System.out.println(pub);
    }
}
