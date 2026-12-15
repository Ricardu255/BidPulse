package com.bidpulse.auth;

import com.bidpulse.api.BizException;
import com.bidpulse.config.BidPulseProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;

/**
 * RS256 三段式 JWS 编解码器：只负责签名、验签与载荷解析，不关心账号/刷新白名单等业务语义。
 *
 * <p>签名固定 {@code SHA256withRSA}，签名比较使用 {@link MessageDigest#isEqual}（常量时间）；
 * token 格式 {@code base64url(header).base64url(payload).base64url(sig)}，验签覆盖全部字段。
 */
@Slf4j
@Component
public class Rs256TokenCodec {

    /** JWS 头固定为 RS256 JWT；签名覆盖「header.payload」的 base64url 原文 */
    private static final String HEADER_B64 =
            Base64.getUrlEncoder().withoutPadding()
                    .encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

    private final KeyPair keyPair;
    private final ObjectMapper objectMapper;

    @Autowired
    public Rs256TokenCodec(BidPulseProperties props, ObjectMapper objectMapper) {
        this(RsaKeys.resolve(props.getAuth()), objectMapper);
    }

    Rs256TokenCodec(KeyPair keyPair, ObjectMapper objectMapper) {
        this.keyPair = keyPair;
        this.objectMapper = objectMapper;
    }

    /**
     * 签发一段 RS256 JWS。
     *
     * @param type 令牌类型（access / refresh）
     * @param sub  用户名
     * @param role 角色名
     * @param jti  令牌唯一 ID
     * @param exp  过期时间（epoch 秒）
     */
    public String issue(String type, String sub, String role, String jti, long exp) throws Exception {
        long iat = Instant.now().getEpochSecond();
        String payloadJson = objectMapper.writeValueAsString(
                new TokenPayload(sub, role, type, jti, exp, iat));
        String payloadB64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        byte[] signature = sign((HEADER_B64 + "." + payloadB64).getBytes(StandardCharsets.UTF_8));
        return HEADER_B64 + "." + payloadB64 + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
    }

    /**
     * 验签 + 解析 + 类型与过期校验；不符合预期类型或已过期抛 401。
     */
    public TokenPayload parse(String token, String expectedType) {
        if (token == null || token.isBlank()) {
            throw BizException.unauthorized("令牌缺失");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            throw BizException.unauthorized("令牌格式错误");
        }
        try {
            byte[] signedContent = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8);
            byte[] expected = sign(signedContent);
            byte[] actual = Base64.getUrlDecoder().decode(parts[2]);
            if (!MessageDigest.isEqual(expected, actual)) {
                throw BizException.unauthorized("令牌验签失败");
            }
            JsonNode payload = objectMapper.readTree(Base64.getUrlDecoder().decode(parts[1]));
            long exp = payload.path("exp").asLong(0);
            if (exp <= Instant.now().getEpochSecond()) {
                throw BizException.unauthorized("令牌已过期");
            }
            if (!expectedType.equals(payload.path("typ").asString())) {
                // access 当 refresh 用（或反之）一律拒绝：两种令牌的攻击面与撤销模型不同
                throw BizException.unauthorized("令牌类型不匹配");
            }
            return new TokenPayload(
                    payload.path("sub").asString(null),
                    payload.path("role").asString(null),
                    payload.path("typ").asString(),
                    payload.path("jti").asString(null),
                    exp,
                    payload.path("iat").asLong(0));
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.debug("令牌解析异常: {} - {}", e.getClass().getSimpleName(), e.getMessage());
            throw BizException.unauthorized("令牌解析失败");
        }
    }

    private byte[] sign(byte[] content) throws Exception {
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(keyPair.getPrivate());
        signature.update(content);
        return signature.sign();
    }

    record TokenPayload(String sub, String role, String typ, String jti, long exp, long iat) {
    }
}
