package com.hmdp.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * 秒杀业务指标，随 Actuator 一起暴露给 Prometheus：
 * 1. hmdp_seckill_requests_total{result=created|out_of_stock|duplicate} 秒杀结果计数
 * 2. hmdp_seckill_blocked_total{type=...} 限流/熔断/降级兜底次数
 * 3. hmdp_seckill_reconcile_total{action=...} 定时对账修正次数
 * 4. hmdp_seckill_dead_letter_total{action=...} 转入死信流的消息数
 * 访问 /actuator/prometheus 即可抓取
 */
@Component
public class SeckillMetrics {

    private final MeterRegistry meterRegistry;

    public SeckillMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /**
     * 记录一次秒杀业务结果
     */
    public void recordResult(String result) {
        Counter.builder("hmdp.seckill.requests")
                .description("秒杀请求结果计数")
                .tag("result", result)
                .register(meterRegistry)
                .increment();
    }

    /**
     * 记录一次 Sentinel 限流/熔断或业务降级兜底
     */
    public void recordBlocked(String type) {
        Counter.builder("hmdp.seckill.blocked")
                .description("秒杀请求被限流熔断或降级兜底的次数")
                .tag("type", type)
                .register(meterRegistry)
                .increment();
    }

    /**
     * 记录一次对账修正
     */
    public void recordReconcile(String action) {
        Counter.builder("hmdp.seckill.reconcile")
                .description("秒杀库存/标记对账修正次数")
                .tag("action", action)
                .register(meterRegistry)
                .increment();
    }

    /**
     * 记录一条因超过最大重试次数而转入死信流的订单消息
     */
    public void recordDeadLetter(String action) {
        Counter.builder("hmdp.seckill.dead_letter")
                .description("超过最大重试次数转入死信流的订单消息数")
                .tag("action", action)
                .register(meterRegistry)
                .increment();
    }
}
