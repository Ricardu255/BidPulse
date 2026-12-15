package com.bidpulse.auth;

import java.time.Duration;

/**
 * 刷新令牌白名单存储。
 *
 * <p><b>为什么 refresh 需要白名单而 access 不需要</b>：access 15 分钟自然过期，
 * 泄露窗口有限；refresh 7 天，必须能「立即撤销」——白名单（jti 键）让撤销变成一次
 * DEL，注销/轮转失败/管理员踢人都即时生效。这是吸收 zhiguang 双令牌设计的核心一环。
 *
 * <p><b>失败语义（fail-closed）</b>：{@link #put} 返回 false 时登录必须失败——
 * 白名单写不进去的 refresh 无法撤销，等于发了一张 7 天不可回收的门票。
 * revoke 允许尽力而为（注销失败只多留一个已不受信任的 jti，且轮转会在下次刷新时拦截）。
 */
public interface RefreshTokenStore {

    /**
     * 白名单登记一个 refresh jti。
     *
     * @return true = 登记成功；false = 存储不可用（调用方必须让登录失败）
     */
    boolean put(String jti, String username, Duration ttl);

    /**
     * 原子轮转：仅当 jti 存在且属于该用户时删除并返回 true（单次有效）。
     * false = jti 不在白名单（过期/已用/已撤销/伪造）——刷新必须被拒绝。
     */
    boolean rotate(String jti, String username);

    /** 撤销（注销）。best-effort：重复撤销幂等，存储故障不抛异常。 */
    void revoke(String jti);
}
