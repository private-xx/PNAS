package com.pnas.server.stream;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.ServerSessionRepository;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.domain.User;
import com.pnas.server.stream.domain.StreamTicket;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class StreamTicketService {

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final SecureRandom random = new SecureRandom();
    private final StreamTicketRepository tickets;
    private final UserRepository users;
    private final ServerSessionRepository sessions;
    private final StreamNodeAccess access;
    private final long ttlSeconds;

    public record IssuedTicket(String ticket, Instant expiresAt) {}

    StreamTicketService(StreamTicketRepository tickets, UserRepository users, ServerSessionRepository sessions,
                        StreamNodeAccess access, PnasProperties properties) {
        this.tickets = tickets;
        this.users = users;
        this.sessions = sessions;
        this.access = access;
        this.ttlSeconds = properties.stream().ticketTtlSeconds();
    }

    /** 受信内部调用可不绑定持久化会话；已有会话仍须有效。HTTP 入口使用 issueForSession。 */
    @Transactional
    public IssuedTicket issue(SessionPrincipal me, UUID nodeId) {
        return issue(me, nodeId, false);
    }

    /** HTTP 签发还需锁后复核原会话，防止停用再启用、角色改回原值后沿用在途身份。 */
    @Transactional
    IssuedTicket issueForSession(SessionPrincipal me, UUID nodeId) {
        return issue(me, nodeId, true);
    }

    private IssuedTicket issue(SessionPrincipal me, UUID nodeId, boolean requireSession) {
        // 与 UserService 的角色、启停事务串行：先签发则随后被删除，后签发则按锁后身份检查。
        users.findForUpdateByIdAndStatus(me.userId(), User.Status.ACTIVE)
            .filter(user -> user.getRole() == me.role()).orElseThrow(StreamTicketService::unauthorized);
        var session = Optional.ofNullable(me.sessionId()).flatMap(sessions::findById);
        if (requireSession && session.isEmpty()) throw unauthorized();
        session.ifPresent(s -> {
            if (!s.getUser().getId().equals(me.userId()) || !s.isValid(Instant.now())) throw unauthorized();
        });
        access.requireReadableFile(me, nodeId, null);
        Instant now = Instant.now();
        byte[] entropy = new byte[32];
        random.nextBytes(entropy);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
        Instant expiresAt = now.plusSeconds(ttlSeconds);
        tickets.deleteExpired(now);
        tickets.save(new StreamTicket(hash(raw), me.userId(), nodeId, expiresAt, now));
        return new IssuedTicket(raw, expiresAt);
    }

    @Transactional(readOnly = true)
    public SessionPrincipal verifyTicket(String rawTicket, UUID nodeId) {
        if (rawTicket == null || !TOKEN.matcher(rawTicket).matches()) throw unauthorized();
        var ticket = tickets.findByTokenHash(hash(rawTicket))
            .filter(value -> value.getNodeId().equals(nodeId) && value.getExpiresAt().isAfter(Instant.now()))
            .orElseThrow(StreamTicketService::unauthorized);
        var user = users.findById(ticket.getUserId()).filter(value -> value.getStatus() == User.Status.ACTIVE)
            .orElseThrow(StreamTicketService::unauthorized);
        var principal = new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), null);
        access.requireReadableFile(principal, nodeId, null);
        return principal;
    }

    private static String hash(String rawTicket) {
        return Sha256.hex(rawTicket.getBytes(StandardCharsets.UTF_8));
    }

    private static BusinessException unauthorized() {
        return new BusinessException(ErrorCode.UNAUTHORIZED, HttpStatus.UNAUTHORIZED, "播放票据无效或已过期");
    }
}
