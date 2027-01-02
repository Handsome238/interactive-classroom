package edu.classroom.infrastructure.security;
import edu.classroom.identity.SessionExpiryFilter;
import edu.classroom.shared.api.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.*;
import org.springframework.security.web.context.*;
import org.springframework.security.web.csrf.*;
import org.springframework.session.config.SessionRepositoryCustomizer;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
@Configuration @EnableMethodSecurity
public class SecurityConfiguration {
    @Bean SessionRepositoryCustomizer<JdbcIndexedSessionRepository> fixedLifetimeSessions() {
        // 登录后会话按固定 8 小时到期，普通请求无需只为刷新 LAST_ACCESS_TIME 触发数据库写事务。
        return sessions -> sessions.setUpdateSessionQuery("""
            UPDATE %TABLE_NAME%
            SET SESSION_ID = ?, LAST_ACCESS_TIME = ?, MAX_INACTIVE_INTERVAL = ?, EXPIRY_TIME = ?, PRINCIPAL_NAME = ?
            WHERE PRIMARY_ID = ? AND (PRINCIPAL_NAME IS NULL OR MAX_INACTIVE_INTERVAL < 28800)
            """);
    }
    @Bean PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(12); }
    @Bean CsrfTokenRepository csrfRepository() { return new HttpSessionCsrfTokenRepository(); }
    @Bean SecurityContextRepository securityContextRepository() { return new HttpSessionSecurityContextRepository(); }
    @Bean @Order(1) SecurityFilterChain management(HttpSecurity http,PasswordEncoder encoder,
            @Value("${app.management.username}") String username,@Value("${app.management.password}") String password) throws Exception {
        if(password.length()<16) throw new IllegalStateException("MANAGEMENT_PASSWORD must contain at least 16 characters");
        var users=new InMemoryUserDetailsManager(User.withUsername(username).password(encoder.encode(password)).roles("OPS").build());
        var provider=new DaoAuthenticationProvider(users);provider.setPasswordEncoder(encoder);
        http.securityMatcher(EndpointRequest.toAnyEndpoint()).authenticationProvider(provider)
            .authorizeHttpRequests(a->a.anyRequest().hasRole("OPS"))
            .httpBasic(b->{ }).csrf(c->c.disable()).sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
        return http.build();
    }
    @Bean @Order(2) SecurityFilterChain application(HttpSecurity http,ErrorWriter errors,CsrfTokenRepository csrf,
            SecurityContextRepository contexts,@Value("${app.allowed-origins}") String origins) throws Exception {
        http.authorizeHttpRequests(a->a.requestMatchers("/api/v1/auth/csrf","/api/v1/auth/login").permitAll().anyRequest().authenticated())
            .securityContext(c->c.securityContextRepository(contexts).requireExplicitSave(true))
            .csrf(c->c.csrfTokenRepository(csrf).csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()))
            .requestCache(c->c.disable()).formLogin(c->c.disable()).httpBasic(c->c.disable()).logout(c->c.disable())
            .exceptionHandling(e->e.authenticationEntryPoint((req,res,ex)->errors.write(res,ErrorCode.AUTH_REQUIRED))
                .accessDeniedHandler((req,res,ex)->errors.write(res,ex instanceof CsrfException?ErrorCode.CSRF_INVALID:ErrorCode.FORBIDDEN)))
            .addFilterBefore(new OriginFilter(new HashSet<>(Arrays.asList(origins.split(","))),errors),CsrfFilter.class)
            .addFilterAfter(new SessionExpiryFilter(errors),SecurityContextHolderFilter.class);
        return http.build();
    }
}
