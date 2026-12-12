package com.pnas.server.notify;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.common.error.BusinessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;

@Component
public class WebhookUrlValidator {

    private static final byte[] IPV4_MAPPED_PREFIX = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff};

    @FunctionalInterface
    interface DnsResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final DnsResolver dns;

    public WebhookUrlValidator() {
        this(InetAddress::getAllByName);
    }

    WebhookUrlValidator(DnsResolver dns) {
        this.dns = dns;
    }

    public URI validate(String url, boolean allowPrivateAddresses) {
        if (url == null || url.isBlank()) {
            throw invalid("请填写 Webhook URL");
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw invalid("Webhook URL 格式无效");
        }

        if ((!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme()))
            || uri.getRawUserInfo() != null || uri.getHost() == null || uri.getHost().isBlank()
            || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw invalid("Webhook URL 必须使用 HTTP 或 HTTPS，并包含有效主机且无用户信息");
        }

        InetAddress[] addresses;
        try {
            addresses = dns.resolve(uri.getHost());
        } catch (UnknownHostException e) {
            throw invalid("无法解析 Webhook 主机");
        }
        if (addresses.length == 0) {
            throw invalid("无法解析 Webhook 主机");
        }
        if (!allowPrivateAddresses && Arrays.stream(addresses).anyMatch(WebhookUrlValidator::isNonPublic)) {
            throw invalid("Webhook 主机解析到了受限地址");
        }
        return uri;
    }

    private static boolean isNonPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
            || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            return isNonPublicIpv4(bytes, 0);
        }
        if (Arrays.equals(bytes, 0, 12, IPV4_MAPPED_PREFIX, 0, 12)) {
            return isNonPublicIpv4(bytes, 12);
        }
        return (bytes[0] & 0xfe) == 0xfc; // fc00::/7
    }

    private static boolean isNonPublicIpv4(byte[] bytes, int offset) {
        int first = Byte.toUnsignedInt(bytes[offset]);
        int second = Byte.toUnsignedInt(bytes[offset + 1]);
        int third = Byte.toUnsignedInt(bytes[offset + 2]);
        // 同时覆盖 InetAddress 的检查，使 IPv4-mapped IPv6 遵循相同规则。
        return switch (first) {
            case 0, 10, 127 -> true;
            case 100 -> second >= 64 && second <= 127;
            case 169 -> second == 254;
            case 172 -> second >= 16 && second <= 31;
            case 192 -> second == 168 || (second == 0 && (third == 0 || third == 2));
            case 198 -> second == 18 || second == 19 || (second == 51 && third == 100);
            case 203 -> second == 0 && third == 113;
            default -> first >= 224;
        };
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, message);
    }
}
