package com.bidpulse.auth;

import com.bidpulse.config.BidPulseProperties;
import lombok.extern.slf4j.Slf4j;

import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * 控制台双令牌的 RSA 密钥装载。
 *
 * <p><b>密钥来源</b>：{@code bidpulse.auth.rsa-private-key-pem / rsa-public-key-pem}
 * （PKCS#8 / X.509 PEM 文本，环境变量注入）。两者必须同时提供或同时留空；
 * 留空时启动生成<b>一次性</b>密钥对（本地演示用），重启后所有会话失效——
 * 与旧 HMAC 随机密钥的降级行为一致，prod profile 由 {@code ProductionConfigGuard}
 * 强制显式注入，绝不带一次性密钥上生产。
 *
 * <p>PEM 解析：去掉 BEGIN/END 头尾与换行后 Base64 解码；
 * 私钥走 {@link PKCS8EncodedKeySpec}，公钥走 {@link X509EncodedKeySpec}（openssl 生成的一对能直接加载）。
 */
@Slf4j
final class RsaKeys {

    private static final String ALGORITHM = "RSA";
    private static final int KEY_BITS = 2048;

    private RsaKeys() {
    }

    static KeyPair resolve(BidPulseProperties.Auth cfg) {
        String privatePem = cfg.getRsaPrivateKeyPem();
        String publicPem = cfg.getRsaPublicKeyPem();
        boolean hasPrivate = privatePem != null && !privatePem.isBlank();
        boolean hasPublic = publicPem != null && !publicPem.isBlank();

        if (!hasPrivate && !hasPublic) {
            log.warn("未配置 RSA 密钥对，已生成一次性密钥；重启后所有控制台会话失效（生产请注入 PEM）");
            return generate();
        }
        if (hasPrivate != hasPublic) {
            throw new IllegalStateException(
                    "bidpulse.auth.rsa-private-key-pem 与 rsa-public-key-pem 必须同时提供或同时留空");
        }
        try {
            KeyFactory factory = KeyFactory.getInstance(ALGORITHM);
            PrivateKey privateKey = factory.generatePrivate(
                    new PKCS8EncodedKeySpec(pemDecode(privatePem)));
            PublicKey publicKey = factory.generatePublic(
                    new X509EncodedKeySpec(pemDecode(publicPem)));
            return new KeyPair(publicKey, privateKey);
        } catch (Exception e) {
            throw new IllegalStateException("RSA 密钥解析失败，请检查 PEM 格式（PKCS#8 私钥 / X.509 公钥）", e);
        }
    }

    static KeyPair generate() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(ALGORITHM);
            generator.initialize(KEY_BITS, new SecureRandom());
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException("生成 RSA 密钥对失败", e);
        }
    }

    private static byte[] pemDecode(String pem) {
        String body = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        return Base64.getDecoder().decode(body);
    }
}
