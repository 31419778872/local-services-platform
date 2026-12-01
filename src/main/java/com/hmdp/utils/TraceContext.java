package com.hmdp.utils;

import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import org.slf4j.MDC;

/**
 * MDC 链路上下文：
 * 统一 traceId / userId 在 MDC 中的 key，方便 Web 线程与异步消费线程之间传递链路标识
 */
public class TraceContext {

    /**
     * 链路 ID，日志 pattern 中通过 %X{traceId} 输出
     */
    public static final String TRACE_ID = "traceId";

    /**
     * 当前登录用户 ID，日志 pattern 中通过 %X{userId} 输出
     */
    public static final String USER_ID = "userId";

    /**
     * 透传 traceId 的请求头，响应头同名回写，便于前后端按链路排查
     */
    public static final String TRACE_HEADER = "X-Trace-Id";

    /**
     * traceId 合法格式：字母、数字、下划线、中划线，长度 1~64，防止外部传入非法内容污染/伪造日志
     */
    public static final String TRACE_ID_PATTERN = "^[A-Za-z0-9_-]{1,64}$";

    private TraceContext() {
    }

    public static String generateTraceId() {
        return IdUtil.fastSimpleUUID();
    }

    public static String getTraceId() {
        return MDC.get(TRACE_ID);
    }

    public static void setTraceId(String traceId) {
        if (StrUtil.isNotBlank(traceId)) {
            MDC.put(TRACE_ID, traceId);
        }
    }

    public static void setUserId(Object userId) {
        if (userId != null) {
            MDC.put(USER_ID, userId.toString());
        }
    }

    /**
     * 清理本线程的链路信息，避免线程池复用时串链
     */
    public static void clear() {
        MDC.remove(TRACE_ID);
        MDC.remove(USER_ID);
    }
}
