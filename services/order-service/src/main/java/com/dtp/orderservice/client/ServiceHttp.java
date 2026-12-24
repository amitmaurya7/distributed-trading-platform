package com.dtp.orderservice.client;

import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Set;

public final class ServiceHttp {
    private ServiceHttp() {}

    public static RestClient client(URI origin, Duration connect, Duration read) {
        if (origin.getHost() == null || origin.getUserInfo() != null || origin.getQuery() != null
                || origin.getFragment() != null || !Set.of("", "/").contains(origin.getPath())) {
            throw new IllegalArgumentException("Expected a trusted service origin");
        }
        if (!"https".equals(origin.getScheme()) && !("http".equals(origin.getScheme())
                && Set.of("localhost", "127.0.0.1", "[::1]").contains(origin.getHost()))) {
            throw new IllegalArgumentException("Remote service origins require HTTPS");
        }
        if (!connect.isPositive() || !read.isPositive()) {
            throw new IllegalArgumentException("Timeouts must be positive");
        }
        var http = HttpClient.newBuilder().connectTimeout(connect).followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(read);
        return RestClient.builder().baseUrl(origin.toString()).requestFactory(factory).build();
    }
}
