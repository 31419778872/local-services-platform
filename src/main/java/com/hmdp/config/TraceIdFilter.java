package com.hmdp.config;

import cn.hutool.core.util.StrUtil;
import com.hmdp.utils.TraceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * 链路日志入口过滤器（最外层，先于所有拦截器执行）：
 * 1. 优先复用上游透传的 X-Trace-Id，没有则生成新的 traceId
 * 2. 写入 MDC，使本次请求内所有日志自动携带 traceId
 * 3. 响应头回写 X-Trace-Id，并输出一条带耗时/状态码的访问日志
 * 4. finally 中清理 MDC，防止线程复用导致链路串号
 */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@Component
public class TraceIdFilter extends OncePerRequestFilter {

    /**
     * 监控端点不参与业务链路日志，避免 actuator 轮询刷屏
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().startsWith("/actuator");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String traceId = resolveTraceId(request);
        TraceContext.setTraceId(traceId);
        response.setHeader(TraceContext.TRACE_HEADER, traceId);
        long begin = System.currentTimeMillis();
        try {
            filterChain.doFilter(request, response);
        } finally {
            log.info("{} {} -> {} 耗时 {}ms", request.getMethod(), request.getRequestURI(),
                    response.getStatus(), System.currentTimeMillis() - begin);
            TraceContext.clear();
        }
    }

    /**
     * 上游未传或格式非法时生成新 traceId
     */
    private String resolveTraceId(HttpServletRequest request) {
        String traceId = request.getHeader(TraceContext.TRACE_HEADER);
        return StrUtil.isNotBlank(traceId) && traceId.matches(TraceContext.TRACE_ID_PATTERN)
                ? traceId
                : TraceContext.generateTraceId();
    }
}
