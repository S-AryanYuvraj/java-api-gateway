package com.aryan.gateway.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aryan.gateway.config.GatewayProperties;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Proxy behaviour against a raw-socket upstream that records exactly what it
 * received, so header forwarding can be asserted on the wire.
 */
class ProxyControllerTest {

    private record Upstream(ServerSocket socket, AtomicReference<String> received, Thread thread) {
    }

    private static Upstream startUpstream() throws Exception {
        ServerSocket socket = new ServerSocket(0);
        AtomicReference<String> received = new AtomicReference<>("");
        Thread thread = new Thread(() -> {
            try (Socket conn = socket.accept()) {
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                StringBuilder request = new StringBuilder();
                String line;
                int contentLength = 0;
                while ((line = reader.readLine()) != null && !line.isEmpty()) {
                    request.append(line).append("\n");
                    if (line.toLowerCase().startsWith("content-length:")) {
                        contentLength = Integer.parseInt(line.substring(15).trim());
                    }
                }
                char[] body = new char[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int n = reader.read(body, read, contentLength - read);
                    if (n < 0) {
                        break;
                    }
                    read += n;
                }
                request.append(body, 0, read);
                received.set(request.toString());
                byte[] payload = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                OutputStream out = conn.getOutputStream();
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                        + "Content-Length: " + payload.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(payload);
                out.flush();
            } catch (Exception ignored) {
                // test teardown closes the socket
            }
        });
        thread.setDaemon(true);
        thread.start();
        return new Upstream(socket, received, thread);
    }

    private static ProxyController controllerFor(int upstreamPort) {
        GatewayProperties props = new GatewayProperties(
                new GatewayProperties.RateLimit("memory", 20, 5, 10),
                List.of(new GatewayProperties.Route("/gateway/users",
                        "http://127.0.0.1:" + upstreamPort)),
                false);
        return new ProxyController(props);
    }

    @Test
    void forwardsPathQueryAndBodyButNotIdentityOrHopByHopHeaders() throws Exception {
        Upstream upstream = startUpstream();
        try {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/gateway/users/42");
            request.setRequestURI("/gateway/users/42");
            request.setQueryString("verbose=true");
            request.setContent("{\"name\":\"a\"}".getBytes(StandardCharsets.UTF_8));
            request.addHeader("Content-Type", "application/json");
            request.addHeader("X-Api-Key", "do-not-forward-me");
            request.addHeader("X-User-Id", "user-123");
            request.addHeader("Expect", "100-continue");
            request.addHeader("Authorization", "Bearer upstream-token");

            ResponseEntity<byte[]> response =
                    controllerFor(upstream.socket().getLocalPort()).proxy(request);
            upstream.thread().join(5000);

            assertEquals(200, response.getStatusCode().value());
            String received = upstream.received().get();
            assertTrue(received.startsWith("POST /42?verbose=true"), received);
            assertTrue(received.contains("{\"name\":\"a\"}"), received);
            assertTrue(received.toLowerCase().contains("authorization: bearer upstream-token"),
                    received);
            assertFalse(received.contains("do-not-forward-me"),
                    "gateway identity header must not reach upstream: " + received);
            assertFalse(received.toLowerCase().contains("x-user-id"), received);
            assertFalse(received.toLowerCase().contains("expect:"), received);
        } finally {
            upstream.socket().close();
        }
    }

    @Test
    void oversizedRequestBodyIs413() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/gateway/users/1");
        request.setRequestURI("/gateway/users/1");
        request.setContent(new byte[ProxyController.MAX_REQUEST_BODY_BYTES + 1]);
        ResponseEntity<byte[]> response = controllerFor(1).proxy(request);
        assertEquals(413, response.getStatusCode().value());
    }

    @Test
    void unknownRouteIs404WithoutEchoingPath() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/gateway/nope/1");
        request.setRequestURI("/gateway/nope/1");
        ResponseEntity<byte[]> response = controllerFor(1).proxy(request);
        assertEquals(404, response.getStatusCode().value());
        assertFalse(new String(response.getBody(), StandardCharsets.UTF_8).contains("nope"));
    }
}
