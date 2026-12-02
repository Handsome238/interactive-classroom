package edu.classroom.identity;
import edu.classroom.shared.api.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.time.Instant;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
public class SessionExpiryFilter extends OncePerRequestFilter {
    private final ErrorWriter errors;
    public SessionExpiryFilter(ErrorWriter errors) { this.errors=errors; }
    @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain) throws ServletException,IOException {
        var session=req.getSession(false);
        if(session!=null && session.getAttribute(AuthController.EXPIRES_AT) instanceof Instant until && !Instant.now().isBefore(until)) {
            session.invalidate();SecurityContextHolder.clearContext();
            if(!req.getRequestURI().equals("/api/v1/auth/csrf")) { errors.write(res,ErrorCode.AUTH_REQUIRED);return; }
        }
        chain.doFilter(req,res);
    }
}
