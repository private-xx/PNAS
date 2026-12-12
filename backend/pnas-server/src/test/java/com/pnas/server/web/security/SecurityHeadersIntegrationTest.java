package com.pnas.server.web.security;

import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.ServerSessionRepository;
import com.pnas.server.iam.UserService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@AutoConfigureMockMvc
class SecurityHeadersIntegrationTest extends AbstractIntegrationTest {

    private static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
        + "img-src 'self' data: blob:; media-src 'self' blob:; connect-src 'self'; worker-src 'self' blob:; "
        + "object-src 'none'; frame-ancestors 'none'; base-uri 'self'; form-action 'self'";
    private static final String HSTS = "Strict-Transport-Security";

    @Autowired MockMvc mvc;
    @Autowired UserService users;
    @Autowired ServerSessionRepository sessions;

    @Test
    void authorizedApiAndUnauthorizedResponsesIncludeBaselineWithoutHstsOnHttp() throws Exception {
        String cookie = mvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"username":"admin","password":"admin-secret"}
                    """))
            .andExpect(status().isOk())
            .andReturn().getResponse().getHeader(HttpHeaders.SET_COOKIE).split(";", 2)[0];

        expectBaseline(mvc.perform(get("/api/v1/auth/session").header(HttpHeaders.COOKIE, cookie))
            .andExpect(status().isOk()))
            .andExpect(header().doesNotExist(HSTS));
        expectBaseline(mvc.perform(get("/api/v1/media/timeline")).andExpect(status().isUnauthorized()))
            .andExpect(header().doesNotExist(HSTS));
    }

    @Test
    void forwardedHttpsEnablesHstsWhileSessionRecordsTheConnectionIp() throws Exception {
        String username = "headers-" + UUID.randomUUID().toString().substring(0, 8);
        users.createMember(username, "Headers", "secret123");
        String cookie = expectBaseline(mvc.perform(post("/api/v1/auth/login")
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-For", "203.0.113.5")
                .with(request -> {
                    request.setRemoteAddr("192.0.2.50");
                    return request;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"secret123\"}"))
            .andExpect(status().isOk()))
            .andExpect(header().string(HSTS, "max-age=31536000; includeSubDomains"))
            .andReturn().getResponse().getHeader(HttpHeaders.SET_COOKIE).split(";", 2)[0];
        String token = cookie.split("=", 2)[1];
        var session = sessions.findByTokenHash(SessionAuthFilter.sha256(token)).orElseThrow();
        assertThat(session.getClientIp()).isEqualTo("192.0.2.50");
    }

    private static ResultActions expectBaseline(ResultActions response) throws Exception {
        return response
            .andExpect(header().string("Content-Security-Policy", CSP))
            .andExpect(header().string("X-Frame-Options", "DENY"))
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("Referrer-Policy", "strict-origin-when-cross-origin"))
            .andExpect(header().string("Permissions-Policy", "camera=(), microphone=(), geolocation=()"));
    }
}
