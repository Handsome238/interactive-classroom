package edu.classroom.identity;
import edu.classroom.shared.api.*;
import edu.classroom.realtime.domain.SessionRevoked;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.web.context.WebApplicationContext;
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
            String id=session.getId();session.invalidate();SecurityContextHolder.clearContext();
            if(req.getServletContext().getAttribute(WebApplicationContext.ROOT_WEB_APPLICATION_CONTEXT_ATTRIBUTE) instanceof ApplicationEventPublisher events)
                events.publishEvent(new SessionRevoked(id));
            if(!req.getRequestURI().equals("/api/v1/auth/csrf")) { errors.write(res,ErrorCode.AUTH_REQUIRED);return; }
        }
        chain.doFilter(req,res);
    }
}
