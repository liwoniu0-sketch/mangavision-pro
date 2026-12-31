package com.mangavision.pro.engine

/**
 * 全部可调参数。
 *
 * 设计原则：**每一个影响行为的魔法数字都暴露在这里**，
 * 用户可以在设置页逐项调整，不在代码里硬编码。
 */
data class AdvancedConfig(
    // ===== 重试策略 =====
    /** 整页请求失败后重试次数（重试完才分片） */
    val wholePageRetries: Int = 2,
    /** 分片请求失败后重试次数 */
    val chunkRetries: Int = 1,
    /** 单条请求失败后重试次数 */
    val singleRetries: Int = 1,

    // ===== 分片与并发 =====
    /** 每个分片包含多少块 */
    val chunkSize: Int = 5,
    /** 全局最大并发请求数 */
    val concurrency: Int = 3,

    // ===== 超时（秒）=====
    val connectTimeoutSec: Int = 8,
    val readTimeoutSec: Int = 90,
    val callTimeoutSec: Int = 100,

    // ===== 模型参数 =====
    val temperature: Double = 0.2,
    /** 每块预算 token 数（用于计算 max_tokens） */
    val tokensPerBlock: Int = 200,
    /** max_tokens 上限 */
    val maxTokensCeiling: Int = 8192,

    // ===== 预算控制 =====
    /** 每块预留毫秒数，用于算整页总预算 */
    val budgetPerBlockMs: Long = 4000L,
    val budgetMinMs: Long = 30_000L,
    val budgetMaxMs: Long = 120_000L,
    /** 整页批量成功率达到多少即认为成功（0.0~1.0） */
    val wholePageAcceptRatio: Double = 0.8,

    // ===== 功能开关 =====
    /** 允许局域网明文 HTTP（http://）请求，关闭后仅允许 https:// */
    val allowCleartextHttp: Boolean = true,
    /** 是否翻译拟声词 */
    val translateSfx: Boolean = false,
    /** 是否启用整页优先（关闭则直接分片） */
    val preferWholePage: Boolean = true,
    /** 429 限流时是否退避重试 */
    val backoffOnRateLimit: Boolean = true,
    /** 429 最大退避次数 */
    val backoffAttempts: Int = 2,
    /** 批次结束后自动重试轮数（0=关闭，零点击自动重试） */
    val autoRetryRounds: Int = 0,
    /** 输出清晰度：解码短边上限(像素)。2560=标准/4096=高清/8192=超清；越大越清晰但内存越高 */
    val maxShortSide: Int = 2560,
    /** 译文最小渲染字号(px)，0=关闭。强制译文不小于此字号，即使超出原文字框。小字糊图填28~40 */
    val minRenderTextSize: Int = 0,
    /** 底色框随放大文字一起扩展（避免放大的字溢出框外却没底色）。仅当 minRenderTextSize>0 时生效 */
    val bgExpandWithText: Boolean = false,

    // ===== 渲染参数 =====
    /** 译文最小字号 */
    val minFontSize: Float = 10f,
    /** 译文最大字号 */
    val maxFontSize: Float = 96f,
    /** 气泡内边距 */
    val textPadding: Float = 4f,
    /** 是否竖排输出 */
    val verticalOutput: Boolean = false
) {
    /**
     * 校验并钳制到安全范围。
     *
     * v4.6.1 放宽：在不考虑额度/耗时的前提下，重试、token、预算、超时给到最宽泛范围。
     * 仅保留"会真正导致本地崩溃或数学越界"的硬边界（字体、比例 0~1）。
     * 注意：重试次数再高也受 overBudget() 总预算约束，放宽预算上限才能真正放开重试。
     */
    fun sanitized(): AdvancedConfig = copy(
        wholePageRetries = wholePageRetries.coerceIn(0, 100),
        chunkRetries = chunkRetries.coerceIn(0, 100),
        singleRetries = singleRetries.coerceIn(0, 100),
        chunkSize = chunkSize.coerceIn(1, 500),
        concurrency = concurrency.coerceIn(1, 64),
        connectTimeoutSec = connectTimeoutSec.coerceIn(1, 3600),
        readTimeoutSec = readTimeoutSec.coerceIn(1, 3600),
        callTimeoutSec = callTimeoutSec.coerceIn(1, 7200),
        temperature = temperature.coerceIn(0.0, 2.0),
        tokensPerBlock = tokensPerBlock.coerceIn(50, 100_000),
        maxTokensCeiling = maxTokensCeiling.coerceIn(512, 2_000_000),
        budgetPerBlockMs = budgetPerBlockMs.coerceIn(1000L, 3_600_000L),
        budgetMinMs = budgetMinMs.coerceIn(1000L, 86_400_000L),
        budgetMaxMs = budgetMaxMs.coerceIn(budgetMinMs, 604_800_000L),
        wholePageAcceptRatio = wholePageAcceptRatio.coerceIn(0.0, 1.0),
        backoffAttempts = backoffAttempts.coerceIn(0, 100),
        autoRetryRounds = autoRetryRounds.coerceIn(0, 10),
        maxShortSide = maxShortSide.coerceIn(1280, 8192),
        minRenderTextSize = minRenderTextSize.coerceIn(0, 200),
        minFontSize = minFontSize.coerceIn(6f, 500f),
        maxFontSize = maxFontSize.coerceIn(20f, 2000f),
        textPadding = textPadding.coerceIn(0f, 500f)
    )

    companion object {
        /** 默认配置 */
        val DEFAULT = AdvancedConfig()

        /** 激进模式：更快但可能失败率稍高 */
        val FAST = AdvancedConfig(
            wholePageRetries = 1,
            chunkSize = 8,
            concurrency = 4,
            readTimeoutSec = 60,
            budgetMaxMs = 90_000L
        )

        /** 稳妥模式：更多重试，更慢但成功率最高 */
        val SAFE = AdvancedConfig(
            wholePageRetries = 3,
            chunkRetries = 2,
            singleRetries = 2,
            chunkSize = 4,
            concurrency = 2,
            readTimeoutSec = 120,
            budgetMaxMs = 180_000L
        )
    }
}
