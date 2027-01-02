package edu.classroom.identity;
import edu.classroom.shared.api.*;
import edu.classroom.realtime.application.RateLimitService;
import edu.classroom.realtime.domain.SessionRevoked;
import org.springframework.context.ApplicationEventPublisher;
import jakarta.servlet.http.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.*;
import org.springframework.web.bind.annotation.*;
@RestController @RequestMapping("/api/v1/auth")
public class AuthController {
    public static final String EXPIRES_AT="classroom.absoluteExpiresAt";
    public record LoginRequest(@NotBlank @Size(min=3,max=64) String username,@NotBlank @Size(min=8,max=128) String password) {}
    public record SessionView(SessionUser user,Instant expiresAt,String csrfToken) {}
    private final UserRepository users; private final PasswordEncoder passwords;
    private final CsrfTokenRepository csrf; private final SecurityContextRepository contexts; private final CurrentUser current;
    private final String dummyHash;
    private final RateLimitService rateLimits; private final ApplicationEventPublisher events;
    public AuthController(UserRepository users,PasswordEncoder passwords,CsrfTokenRepository csrf,SecurityContextRepository contexts,CurrentUser current,RateLimitService rateLimits,ApplicationEventPublisher events) {
        this.users=users;this.passwords=passwords;this.csrf=csrf;this.contexts=contexts;this.current=current;
        this.rateLimits=rateLimits;this.events=events;
        this.dummyHash=passwords.encode(UUID.randomUUID().toString());
    }
    @GetMapping("/csrf") public ApiResponse<Map<String,String>> csrf(HttpServletRequest req) {
        var token=(CsrfToken)req.getAttribute(CsrfToken.class.getName());
        String value=token.getToken(); // 初始化匿名数据库会话，两个实例都能验证
        if(req.getSession().getAttribute(EXPIRES_AT)==null) req.getSession().setMaxInactiveInterval(600);
        return ApiResponse.ok(Map.of("csrfToken",value));
    }
    @PostMapping("/login") public ApiResponse<SessionView> login(@Valid @RequestBody LoginRequest body,HttpServletRequest req,HttpServletResponse res) {
        rateLimits.checkLogin(body.username(),req.getRemoteAddr());
        var account=users.findByUsername(body.username());
        boolean valid=passwords.matches(body.password(),account.map(UserRepository.Account::passwordHash).orElse(dummyHash));
        if(account.isEmpty() || !valid) { rateLimits.recordLoginFailure(body.username(),req.getRemoteAddr());throw new BusinessException(ErrorCode.AUTH_FAILED); }
        var user=account.get().user();
        var existing=req.getSession(false);
        if(existing!=null && existing.getAttribute(EXPIRES_AT)!=null) {
            String previousId=existing.getId(); existing.invalidate(); events.publishEvent(new SessionRevoked(previousId)); req.getSession(true);
        } else {
            req.getSession(); req.changeSessionId();
        }
        var expires=Instant.now().plusSeconds(8*3600); req.getSession().setAttribute(EXPIRES_AT,expires);req.getSession().setMaxInactiveInterval(8*3600);
        var context=SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(user,null,List.of(new SimpleGrantedAuthority("ROLE_"+user.role()))));
        SecurityContextHolder.setContext(context);contexts.saveContext(context,req,res);
        var token=csrf.generateToken(req);csrf.saveToken(token,req,res);
        return ApiResponse.ok(new SessionView(user,expires,token.getToken()));
    }
    @GetMapping("/me") public ApiResponse<SessionUser> me() { return ApiResponse.ok(current.require()); }
    @PostMapping("/logout") public ApiResponse<Map<String,Object>> logout(HttpServletRequest req) {
        var session=req.getSession(false);if(session!=null) { String id=session.getId();session.invalidate();events.publishEvent(new SessionRevoked(id)); }SecurityContextHolder.clearContext();return ApiResponse.ok(Map.of());
    }
}
