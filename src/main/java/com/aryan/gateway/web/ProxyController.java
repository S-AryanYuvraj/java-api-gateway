package com.aryan.gateway.web;

import com.aryan.gateway.config.GatewayProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Config-driven reverse proxy: /gateway/** is matched against the routes in
 * application.yml (longest path-prefix wins) and forwarded to that upstream
 * with the remainder of the path and the query string. Callers cannot choose
 * the upstream host -- it comes only from operator config, validated at
 * startup -- so the proxy cannot be pointed at arbitrary internal addresses
 * through the request path. Redirects from upstreams are returned to the
 * caller, never followed.
 *
 * No matching route -> 404. Upstream down or timeout -> 502, so callers can
 * tell "bad path" from "backend dead". Error bodies are fixed strings: they
 * never echo the request path or the internal upstream address.
 *
 * Hop-by-hop headers are dropped in both directions, as are the gateway's
 * own identity headers (X-Api-Key / X-User-Id): they are unvalidated bucket
 * keys, and forwarding them could make an upstream trust them as identity.
 * Authorization and Cookie are forwarded, since upstreams may need them.
 * Request and response bodies are buffered with size caps; streaming and
 * per-upstream connection pooling are future work.
 */
@RestController
public class ProxyController {

    private static final Logger log = LoggerFactory.getLogger(ProxyController.class);

    static final int MAX_REQUEST_BODY_BYTES = 1024 * 1024;        // 1 MiB
    static final int MAX_RESPONSE_BODY_BYTES = 5 * 1024 * 1024;   // 5 MiB

    private static final Set<String> DROP_REQUEST_HEADERS = Set.of(
            "host", "connection", "content-length", "transfer-encoding", "keep-alive",
            "expect", "upgrade", "te", "trailer", "proxy-authorization", "proxy-connection",
            "x-api-key", "x-user-id");

    private static final Set<String> DROP_RESPONSE_HEADERS = Set.of(
            "connection", "content-length", "transfer-encoding", "keep-alive");

    private final GatewayProperties props;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER)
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
            return jsonError(HttpStatus.NOT_FOUND, "no_route");
        }

        byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BODY_BYTES + 1);
        if (body.length > MAX_REQUEST_BODY_BYTES) {
            return jsonError(HttpStatus.PAYLOAD_TOO_LARGE, "request_body_too_large");
        }

        String remainder = path.substring(route.pathPrefix().length());
        String query = request.getQueryString() == null ? "" : "?" + request.getQueryString();
        HttpRequest upstreamRequest;
        try {
            URI target = URI.create(route.upstream() + remainder + query);
            HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                    .timeout(Duration.ofSeconds(5))
                    .method(request.getMethod(),
                            body.length == 0
                                    ? HttpRequest.BodyPublishers.noBody()
                                    : HttpRequest.BodyPublishers.ofByteArray(body));
            request.getHeaderNames().asIterator().forEachRemaining(name -> {
                if (!DROP_REQUEST_HEADERS.contains(name.toLowerCase())) {
                    request.getHeaders(name).asIterator()
                            .forEachRemaining(value -> builder.header(name, value));
                }
            });
            upstreamRequest = builder.build();
        } catch (IllegalArgumentException e) {
            // Malformed path/query or a header value HttpClient rejects.
            return jsonError(HttpStatus.BAD_REQUEST, "bad_request");
        }

        try {
            HttpResponse<InputStream> upstream =
                    client.send(upstreamRequest, HttpResponse.BodyHandlers.ofInputStream());
            byte[] responseBody;
            try (InputStream in = upstream.body()) {
                responseBody = in.readNBytes(MAX_RESPONSE_BODY_BYTES + 1);
            }
            if (responseBody.length > MAX_RESPONSE_BODY_BYTES) {
                log.warn("upstream response too large for route {}", route.pathPrefix());
                return jsonError(HttpStatus.BAD_GATEWAY, "upstream_response_too_large");
            }
            ResponseEntity.BodyBuilder out = ResponseEntity.status(upstream.statusCode());
            upstream.headers().map().forEach((name, values) -> {
                if (!DROP_RESPONSE_HEADERS.contains(name.toLowerCase())) {
                    values.forEach(v -> out.header(name, v));
                }
            });
            return out.body(responseBody);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return badGateway(route, e);
        } catch (IOException e) {
            return badGateway(route, e);
        }
    }

    private ResponseEntity<byte[]> badGateway(GatewayProperties.Route route, Exception cause) {
        log.warn("upstream unavailable for route {}: {}", route.pathPrefix(), cause.toString());
        return jsonError(HttpStatus.BAD_GATEWAY, "upstream_unavailable");
    }

    private ResponseEntity<byte[]> jsonError(HttpStatus status, String error) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(("{\"error\":\"" + error + "\"}").getBytes(StandardCharsets.UTF_8));
    }
}
