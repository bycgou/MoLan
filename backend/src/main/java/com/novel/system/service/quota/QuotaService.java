package com.novel.system.service.quota;

/**
 * 按用户维度的生成配额服务。
 *
 * <p>提供两个维度的限制：
 * <ul>
 *   <li><b>当日生成次数</b>：自然日口径，跨日自动清零；</li>
 *   <li><b>并发任务上限</b>：同一用户同时在跑的生成任务数。</li>
 * </ul>
 *
 * <p>计数落在 Redis，因此对多实例部署同样有效，不局限于单 JVM 进程内计数。
 */
public interface QuotaService {

    /**
     * 申请一次生成配额：同时占用当日计数与并发计数。
     *
     * <p>被拒绝时不会占用任何计数（已回滚）。
     *
     * @param userId 用户标识
     * @return 判定结果，含当前用量与上限
     */
    QuotaDecision acquire(String userId);

    /**
     * 释放并发占用。任务结束（无论成功或失败）都应调用。
     *
     * @param userId 用户标识
     */
    void release(String userId);

    /**
     * 只读查询当前用量，不占用配额。
     *
     * @param userId 用户标识
     * @return 判定结果（allowed 恒为 true）
     */
    QuotaDecision usage(String userId);
}
