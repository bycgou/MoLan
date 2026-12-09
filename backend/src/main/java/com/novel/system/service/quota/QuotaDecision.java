package com.novel.system.service.quota;

/**
 * 配额判定结果。
 *
 * @param allowed           是否放行
 * @param reason            拒绝原因（放行时为 null）
 * @param dailyUsed         当日已用生成次数
 * @param dailyLimit        当日生成次数上限
 * @param concurrentRunning 当前在跑任务数
 * @param concurrentLimit   并发任务上限
 */
public record QuotaDecision(
    boolean allowed,
    String reason,
    long dailyUsed,
    int dailyLimit,
    long concurrentRunning,
    int concurrentLimit
) {

    public static QuotaDecision allow(long dailyUsed, int dailyLimit,
                                      long concurrentRunning, int concurrentLimit) {
        return new QuotaDecision(true, null, dailyUsed, dailyLimit,
                concurrentRunning, concurrentLimit);
    }

    public static QuotaDecision deny(String reason, long dailyUsed, int dailyLimit,
                                     long concurrentRunning, int concurrentLimit) {
        return new QuotaDecision(false, reason, dailyUsed, dailyLimit,
                concurrentRunning, concurrentLimit);
    }
}
