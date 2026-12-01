package com.hmdp.controller;


import com.alibaba.csp.sentinel.annotation.SentinelResource;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeException;
import com.alibaba.csp.sentinel.slots.block.flow.FlowException;
import com.alibaba.csp.sentinel.slots.block.flow.param.ParamFlowException;
import com.hmdp.config.SeckillMetrics;
import com.hmdp.config.SentinelConfig;
import com.hmdp.dto.Result;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.service.IVoucherService;
import com.hmdp.service.impl.VoucherOrderServiceImpl;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * <p>
 *  前端控制器
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@RestController
@RequestMapping("/voucher-order")
@Slf4j
public class VoucherOrderController {
    @Resource
    private IVoucherOrderService voucherOrderService;
    @Resource
    private SeckillMetrics seckillMetrics;

    /**
     * 秒杀接口：Sentinel 限流 + 热点参数限流（按 voucherId）+ 熔断降级
     * blockHandler 处理限流/熔断拦截（BlockException），fallback 处理业务异常
     */
    @PostMapping("seckill/{id}")
    @SentinelResource(
            value = SentinelConfig.SECKILL_RESOURCE,
            blockHandler = "seckillBlockHandler",
            fallback = "seckillFallback"
    )
    public Result seckillVoucher(@PathVariable("id") Long voucherId) {
        return voucherOrderService.seckillVoucher(voucherId);
    }

    /**
     * 限流/熔断兜底方法：签名 = 原方法参数 + BlockException，返回值一致
     */
    public Result seckillBlockHandler(Long voucherId, BlockException ex) {
        // 限流/熔断事件计数，供 /actuator/prometheus 监控告警
        seckillMetrics.recordBlocked(ex.getClass().getSimpleName());
        if (ex instanceof ParamFlowException) {
            // 热点参数限流：同一个 voucherId 请求超阈
            log.warn("秒杀热点参数限流，voucherId: {}", voucherId);
            return Result.fail("该商品太火爆，请求过于频繁，请稍后再试");
        }
        if (ex instanceof DegradeException) {
            // 熔断降级：下游 Redis/DB 变慢或持续异常，短路保护
            log.warn("秒杀服务熔断中，voucherId: {}", voucherId);
            return Result.fail("系统繁忙，请稍后再试");
        }
        if (ex instanceof FlowException) {
            // 接口整体 QPS 限流
            log.warn("秒杀接口限流，voucherId: {}", voucherId);
            return Result.fail("活动太火爆，请稍后再试");
        }
        return Result.fail("请求被限流，请稍后再试");
    }

    /**
     * 业务异常降级兜底方法：签名 = 原方法参数 + Throwable，返回值一致
     * 例如 Redis 不可用、Lua 执行异常等，避免直接抛 500
     */
    public Result seckillFallback(Long voucherId, Throwable throwable) {
        seckillMetrics.recordBlocked("fallback_" + throwable.getClass().getSimpleName());
        log.error("秒杀业务异常，voucherId: {}", voucherId, throwable);
        return Result.fail("秒杀服务异常，请稍后再试");
    }
}
