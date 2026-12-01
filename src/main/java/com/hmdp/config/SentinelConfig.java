package com.hmdp.config;

import com.alibaba.csp.sentinel.annotation.aspectj.SentinelResourceAspect;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.param.ParamFlowItem;
import com.alibaba.csp.sentinel.slots.block.flow.param.ParamFlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.param.ParamFlowRuleManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.annotation.PostConstruct;
import java.util.Arrays;
import java.util.Collections;

/**
 * Sentinel 接入配置：
 * 1. 注册 @SentinelResource 注解切面
 * 2. 编码方式初始化三类规则（秒杀接口限流、热点参数限流、服务降级/熔断）
 * 说明：这里采用硬编码加载规则，保证服务重启后规则依然生效；
 * 如需接入 Sentinel 控制台动态修改规则，启动时加 JVM 参数：
 * -Dproject.name=hmdp -Dcsp.sentinel.dashboard.server=localhost:8080
 */
@Configuration
@Slf4j
public class SentinelConfig {

    /**
     * 秒杀接口的 Sentinel 资源名
     */
    public static final String SECKILL_RESOURCE = "voucher:seckill";

    @Bean
    public SentinelResourceAspect sentinelResourceAspect() {
        return new SentinelResourceAspect();
    }

    @PostConstruct
    public void initRules() {
        initFlowRules();
        initParamFlowRules();
        initDegradeRules();
        log.info("Sentinel 规则加载完成：限流 + 热点参数限流 + 熔断降级");
    }

    /**
     * 接口限流规则：秒杀资源整体 QPS 上限，抵御高并发刷接口
     * 超过阈值直接快速失败，走 blockHandler 兜底
     */
    private void initFlowRules() {
        FlowRule rule = new FlowRule(SECKILL_RESOURCE);
        rule.setGrade(RuleConstant.FLOW_GRADE_QPS);
        // 单机秒杀接口整体 QPS 上限，按压测容量调整
        rule.setCount(200);
        rule.setLimitApp(RuleConstant.LIMIT_APP_DEFAULT);
        FlowRuleManager.loadRules(Collections.singletonList(rule));
    }

    /**
     * 热点参数限流规则：按方法第 0 个参数（voucherId）维度限流
     * 防止某个爆款秒杀商品被刷子集中刷，拖垮整个接口
     */
    private void initParamFlowRules() {
        ParamFlowRule rule = new ParamFlowRule(SECKILL_RESOURCE)
                .setParamIdx(0)                                  // 第 0 个入参：voucherId
                .setGrade(RuleConstant.FLOW_GRADE_QPS)
                .setCount(20);                                   // 每个 voucherId 默认 20 QPS（统计窗口固定 1 秒）

        // 针对特定热点商品单独设置更严格的阈值（例外项）：voucherId=1 的商品只允许 5 QPS
        ParamFlowItem hotItem = new ParamFlowItem()
                .setObject("1")
                .setClassType(Long.class.getName())
                .setCount(5);
        rule.setParamFlowItemList(Collections.singletonList(hotItem));

        ParamFlowRuleManager.loadRules(Collections.singletonList(rule));
    }

    /**
     * 服务降级（熔断）规则：
     * 1. 慢调用比例熔断：下游（Redis/DB）变慢时快速失败，避免线程堆积雪崩
     * 2. 异常比例熔断：下游持续报错时熔断，给服务恢复时间
     * 熔断期间请求直接走 blockHandler（DegradeException）
     */
    private void initDegradeRules() {
        // 慢调用比例：10s 窗口内请求数 >= 20 且 RT > 200ms 的慢调用比例 >= 60%，熔断 30s
        DegradeRule rtRule = new DegradeRule(SECKILL_RESOURCE)
                .setGrade(RuleConstant.DEGRADE_GRADE_RT)
                .setCount(200)                    // 慢调用的 RT 阈值（ms）
                .setSlowRatioThreshold(0.6)       // 慢调用比例阈值
                .setMinRequestAmount(20)          // 触发熔断的最小请求数
                .setStatIntervalMs(10000)         // 统计窗口（ms）
                .setTimeWindow(30);               // 熔断时长（s）

        // 异常比例：10s 窗口内请求数 >= 20 且异常比例 >= 50%，熔断 30s
        DegradeRule exRule = new DegradeRule(SECKILL_RESOURCE)
                .setGrade(RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO)
                .setCount(0.5)                    // 异常比例阈值
                .setMinRequestAmount(20)
                .setStatIntervalMs(10000)
                .setTimeWindow(30);

        DegradeRuleManager.loadRules(Arrays.asList(rtRule, exRule));
    }
}
