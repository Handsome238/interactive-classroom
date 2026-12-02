package edu.classroom.shared.api;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
@Component @Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter extends OncePerRequestFilter {
    @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain) throws IOException,ServletException {
        String id=UUID.randomUUID().toString(); // 不信任客户端传来的日志标识
        MDC.put("requestId",id); res.setHeader("X-Request-Id",id);
        try { chain.doFilter(req,res); } finally { MDC.remove("requestId"); }
    }
}
