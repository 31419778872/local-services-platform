package com.hmdp.service;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.utils.TraceContext;
import org.redisson.api.RBlockingQueue;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Service
public class OrderTimeoutService {

    private static final Logger log = LoggerFactory.getLogger(OrderTimeoutService.class);

    @Autowired
    private RedissonClient redissonClient;

    @Autowired
    private IVoucherOrderService voucherOrderService;

    private final ExecutorService es = Executors.newSingleThreadExecutor();

    @PostConstruct
    private void init() {
        es.submit(() -> {
            RBlockingQueue<Long> blockingQueue = redissonClient.getBlockingQueue("order:timeout");
            log.info("订单超时处理服务已启动。");
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Long orderId = blockingQueue.take();
                    // 超时关单是独立线程，按订单号生成链路 ID，便于用订单号反查处理日志
                    TraceContext.setTraceId("timeout-" + orderId);
                    // 延迟队列只存了订单号，补查一次订单（主键查询）以补齐 MDC 中的 userId
                    VoucherOrder order = voucherOrderService.getById(orderId);
                    if (order != null) {
                        TraceContext.setUserId(order.getUserId());
                    }
                    try {
                        log.info("处理超时订单，ID: {}，用户ID: {}", orderId, order == null ? null : order.getUserId());
                        voucherOrderService.closeOrderAndRestoreStock(orderId);
                    } finally {
                        TraceContext.clear();
                    }
                } catch (InterruptedException e) {
                    log.warn("订单超时处理线程被中断。");
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    log.error("处理超时订单时发生异常", e);
                }
            }
        });
    }

    @PreDestroy
    private void shutdown() {
        log.info("开始关闭订单超时处理服务...");
        es.shutdownNow();
        try {
            if (!es.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("订单超时处理服务在5秒内未能关闭...");
            }
        } catch (InterruptedException e) {
            log.error("关闭订单超时处理服务时被中断", e);
            Thread.currentThread().interrupt();
        }
        log.info("订单超时处理服务已关闭。");
    }
}