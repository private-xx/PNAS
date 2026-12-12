package com.pnas.server.web.security;

import com.pnas.server.auth.ServerSessionRepository;
import com.pnas.server.backup.DeviceRepository;
import com.pnas.server.iam.UserRepository;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.HeaderWriter;
import org.springframework.security.web.header.writers.CacheControlHeadersWriter;
import org.springframework.security.web.header.writers.CompositeHeaderWriter;
import org.springframework.security.web.header.writers.ContentSecurityPolicyHeaderWriter;
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.header.writers.PermissionsPolicyHeaderWriter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.security.web.header.writers.XContentTypeOptionsHeaderWriter;
import org.springframework.security.web.header.writers.XXssProtectionHeaderWriter;
import org.springframework.security.web.header.writers.frameoptions.XFrameOptionsHeaderWriter;

import java.util.List;

@Configuration
public class SecurityConfig {

    public static final String COOKIE = "PNAS_SESSION";
    public static final String CSRF_HEADER = "X-CSRF";
    private static final String STREAM_FILE = "/api/v1/stream/{nodeId:[a-fA-F0-9-]{36}}";
    private static final String HEADERS_WRITTEN = SecurityConfig.class.getName() + ".HEADERS_WRITTEN";
    private static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
        + "img-src 'self' data: blob:; media-src 'self' blob:; connect-src 'self'; worker-src 'self' blob:; "
        + "object-src 'none'; frame-ancestors 'none'; base-uri 'self'; form-action 'self'";

    @Bean
    PasswordEncoder passwordEncoder() { return Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8(); }

    @Bean
    SecurityFilterChain chain(HttpSecurity http, ServerSessionRepository sessions,
                              UserRepository users, DeviceRepository devices) throws Exception {
        // 过滤器在此处内联实例化(而非注册为 @Bean),避免 Spring Boot 将其当作
        // 通用 servlet Filter 二次自动注册,导致同一请求内重复执行两遍。
        SessionAuthFilter sessionFilter = new SessionAuthFilter(sessions, users, devices);
        CsrfGuardFilter csrf = new CsrfGuardFilter(sessions);
        http.csrf(c -> c.disable())
            .headers(headers -> headers.defaultsDisabled().addHeaderWriter(securityHeaders()))
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(a -> a
                // 流式响应的容器内部收尾分派，初始 REQUEST 已完成认证与鉴权。
                .dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/auth/login").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/auth/session").permitAll()
                .requestMatchers(HttpMethod.GET, STREAM_FILE + "/direct", STREAM_FILE + "/master.m3u8",
                    STREAM_FILE + "/{profile}/index.m3u8", STREAM_FILE + "/{profile}/{segment:.+\\.ts}").permitAll()
                .requestMatchers("/actuator/health", "/actuator/info").permitAll()
                .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                .requestMatchers("/api/v1/users", "/api/v1/users/**", "/api/v1/groups", "/api/v1/groups/**")
                    .hasRole("ADMIN")
                .requestMatchers("/api/v1/audit/**", "/api/v1/backup/outbound/**", "/api/v1/backup/scrub/**")
                    .hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/v1/libraries", "/api/v1/libraries/**").hasRole("ADMIN")
                .requestMatchers(HttpMethod.PATCH, "/api/v1/libraries/**").hasRole("ADMIN")
                .requestMatchers(HttpMethod.DELETE, "/api/v1/libraries/**").hasRole("ADMIN")
                .requestMatchers(HttpMethod.PUT, "/api/v1/libraries/**").hasRole("ADMIN")
                .anyRequest().authenticated())
            // 未登录 → 401,已登录但无权 → 403(统一 JSON 错误体,避免默认 HTML/403 混淆)
            .exceptionHandling(e -> e
                .authenticationEntryPoint((req, res, ex) ->
                    writeJson(res, 401, "unauthorized", "未登录或会话已失效"))
                .accessDeniedHandler((req, res, ex) ->
                    writeJson(res, 403, "forbidden", "无权访问")))
            .addFilterBefore(sessionFilter, UsernamePasswordAuthenticationFilter.class)
            .addFilterAfter(csrf, SessionAuthFilter.class);
        return http.build();
    }

    private static HeaderWriter securityHeaders() {
        var writers = new CompositeHeaderWriter(List.of(
            new XContentTypeOptionsHeaderWriter(),
            new XXssProtectionHeaderWriter(),
            new CacheControlHeadersWriter(),
            new XFrameOptionsHeaderWriter(),
            new ContentSecurityPolicyHeaderWriter(CSP),
            new ReferrerPolicyHeaderWriter(ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN),
            new PermissionsPolicyHeaderWriter("camera=(), microphone=(), geolocation=()"),
            new DelegatingRequestMatcherHeaderWriter(HttpServletRequest::isSecure,
                new StaticHeadersWriter("Strict-Transport-Security", "max-age=31536000; includeSubDomains"))));

        // 过滤器退出和流式响应提交都可能触发写入。让两个线程共享一次写入，
        // 并等控制器有机会设定自己的 Cache-Control。
        return (request, response) -> {
            synchronized (request) {
                if (request.getAttribute(HEADERS_WRITTEN) == null) {
                    writers.writeHeaders(request, response);
                    request.setAttribute(HEADERS_WRITTEN, Boolean.TRUE);
                }
            }
        };
    }

    private static void writeJson(jakarta.servlet.http.HttpServletResponse res,
                                  int status, String code, String message) throws java.io.IOException {
        res.setStatus(status);
        res.setContentType(org.springframework.http.MediaType.APPLICATION_JSON_VALUE);
        res.setCharacterEncoding("UTF-8");
        new com.fasterxml.jackson.databind.ObjectMapper()
            .writeValue(res.getWriter(), new com.pnas.server.common.error.ApiError(code, message, null));
    }
}
