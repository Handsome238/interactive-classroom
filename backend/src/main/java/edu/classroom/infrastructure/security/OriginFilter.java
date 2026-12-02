package edu.classroom.infrastructure.security;
import edu.classroom.shared.api.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.Set;
import org.springframework.web.filter.OncePerRequestFilter;
public class OriginFilter extends OncePerRequestFilter {
    private final Set<String> allowed;private final ErrorWriter errors;
    public OriginFilter(Set<String> allowed,ErrorWriter errors) { this.allowed=allowed;this.errors=errors; }
    @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain) throws ServletException,IOException {
        String origin=req.getHeader("Origin");
        if("cross-site".equals(req.getHeader("Sec-Fetch-Site")) || (origin!=null && !allowed.contains(origin))) { errors.write(res,ErrorCode.ORIGIN_REJECTED);return; }
        if(req.getRequestURI().equals("/ws/v1") && origin==null) { errors.write(res,ErrorCode.ORIGIN_REJECTED);return; }
        chain.doFilter(req,res);
    }
}
