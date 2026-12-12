package com.aryan.gateway.web;

import com.aryan.gateway.config.GatewayProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Config-driven reverse proxy: /gateway/** is matched against the routes in
 * application.yml (longest path-prefix wins) and forwarded to that upstream
 * with the remainder of the path. No matching route -> 404. Upstream down or
 * timeout -> 502, so callers can tell "bad path" from "backend dead".
 *
 * Deliberately simple: blocking java.net.http.HttpClient, request body passed
 * through, hop-by-hop headers dropped. Good enough to prove routing; a
 * production gateway would stream bodies and pool connections per upstream.
 */
@RestController
public class ProxyController {

    private static final Set<String> HOP_BY_HOP = Set.of(
            "host", "connection", "content-length", "transfer-encoding", "keep-alive");

    private final GatewayProperties props;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    public ProxyController(GatewayProperties props) {
        this.props = props;
    }

    @RequestMapping("/gateway/**")
    public ResponseEntity<byte[]> proxy(HttpServletRequest request) throws IOException {
        String path = request.getRequestURI();
        GatewayProperties.Route route = props.routes().stream()
                .filter(r -> path.equals(r.pathPrefix()) || path.startsWith(r.pathPrefix() + "/"))
                .max(java.util.Comparator.comparingInt(r -> r.pathPrefix().length()))
                .orElse(null);
        if (route == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(("{\"error\":\"no_route\",\"path\":\"" + path + "\"}").getBytes());
        }

        String remainder = path.substring(route.pathPrefix().length());
        String query = request.getQueryString() == null ? "" : "?" + request.getQueryString();
        URI target = URI.create(route.upstream() + remainder + query);

        byte[] body = request.getInputStream().readAllBytes();
        HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                .timeout(Duration.ofSeconds(5))
                .method(request.getMethod(),
                        body.length == 0
                                ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofByteArray(body));
        request.getHeaderNames().asIterator().forEachRemaining(name -> {
            if (!HOP_BY_HOP.contains(name.toLowerCase())) {
                builder.header(name, request.getHeader(name));
            }
        });

        try {
            HttpResponse<byte[]> upstream =
                    client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            ResponseEntity.BodyBuilder out = ResponseEntity.status(upstream.statusCode());
            upstream.headers().map().forEach((name, values) -> {
                if (!HOP_BY_HOP.contains(name.toLowerCase())) {
                    values.forEach(v -> out.header(name, v));
                }
            });
            return out.body(upstream.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return badGateway(route);
        } catch (IOException e) {
            return badGateway(route);
        }
    }

    private ResponseEntity<byte[]> badGateway(GatewayProperties.Route route) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(("{\"error\":\"upstream_unavailable\",\"upstream\":\""
                        + route.upstream() + "\"}").getBytes());
    }
}
