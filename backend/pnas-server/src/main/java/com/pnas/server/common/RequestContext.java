package com.pnas.server.common;

/** 当前请求的连接 IP，非 HTTP 调用时为空。 */
public final class RequestContext {
    private static final ThreadLocal<String> CLIENT_IP = new ThreadLocal<>();

    private RequestContext() {}

    public static void setClientIp(String ip) {
        CLIENT_IP.set(ip);
    }

    public static String clientIp() {
        return CLIENT_IP.get();
    }

    public static void clear() {
        CLIENT_IP.remove();
    }
}
