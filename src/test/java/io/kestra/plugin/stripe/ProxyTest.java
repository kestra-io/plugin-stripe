package io.kestra.plugin.stripe;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.param.CustomerCreateParams;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.plugin.stripe.balance.Retrieve;

import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@KestraTest
class ProxyTest {
    private static final String USER = "proxy-user";
    private static final String PASSWORD = "proxy-pass";
    private static final String API_KEY = "sk_test_secret_value";
    private static final String BALANCE_JSON = "{\"object\":\"balance\",\"livemode\":false,\"available\":[{\"amount\":100,\"currency\":\"usd\"}],\"pending\":[]}";

    @Inject
    private RunContextFactory runContextFactory;

    private ServerSocket server;
    private volatile int stubStatus = 200;
    private volatile String stubBody = BALANCE_JSON;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();

    private record Seen(String requestLine, Map<String, String> headers, String body) {
        String proxyAuthorization() {
            return headers.get("proxy-authorization");
        }

        boolean authenticated() {
            return expectedHeader().equals(proxyAuthorization());
        }
    }

    @BeforeEach
    void startProxy() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        var thread = new Thread(() ->
        {
            while (!server.isClosed()) {
                try {
                    handle(server.accept());
                } catch (IOException e) {
                    return;
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    @AfterEach
    void stopProxy() throws IOException {
        server.close();
    }

    private void handle(Socket socket) {
        try (socket) {
            socket.setSoTimeout(5000);
            var in = socket.getInputStream();
            var requestLine = readLine(in);
            if (requestLine == null) {
                return;
            }
            Map<String, String> headers = new ConcurrentHashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                var idx = line.indexOf(':');
                headers.put(line.substring(0, idx).toLowerCase(Locale.ROOT), line.substring(idx + 1).trim());
            }
            var length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            var requestBody = new String(in.readNBytes(length), StandardCharsets.UTF_8);
            var entry = new Seen(requestLine, headers, requestBody);
            seen.add(entry);

            String response;
            if (!entry.authenticated()) {
                response = "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"test\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
            } else if (requestLine.startsWith("CONNECT ")) {
                return;
            } else {
                var body = stubBody.getBytes(StandardCharsets.UTF_8);
                response = "HTTP/1.1 " + stubStatus + " X\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n" + stubBody;
            }
            socket.getOutputStream().write(response.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
        } catch (IOException ignored) {
            // client went away
        }
    }

    private static String readLine(InputStream in) throws IOException {
        var out = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                return out.toString(StandardCharsets.ISO_8859_1).replace("\r", "");
            }
            out.write(b);
        }
        return out.size() == 0 ? null : out.toString(StandardCharsets.ISO_8859_1);
    }

    private static String expectedHeader() {
        return "Basic " + Base64.getEncoder().encodeToString((USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
    }

    private ProxyConfiguration httpProxy(String password) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(server.getLocalPort()))
            .username(Property.ofValue(USER))
            .password(Property.ofValue(password))
            .build();
    }

    private AbstractStripe task(ProxyConfiguration proxy) {
        return Retrieve.builder()
            .id("retrieve-" + UUID.randomUUID())
            .type(Retrieve.class.getName())
            .apiKey(Property.ofValue(API_KEY))
            .proxy(proxy)
            .build();
    }

    private StripeClient stripe(AbstractStripe task, String apiBase, int maxNetworkRetries) throws Exception {
        var runContext = runContextFactory.of(Map.of());
        var location = AbstractStripe.validatedProxyLocation(runContext, task.getProxy());
        var builder = StripeClient.builder()
            .setApiKey(API_KEY)
            .setHttpClient(new KestraStripeHttpClient(runContext, task.getProxy(), location))
            .setMaxNetworkRetries(maxNetworkRetries);
        if (apiBase != null) {
            builder.setApiBase(apiBase);
        }
        return builder.build();
    }

    @Test
    void shouldPostFormBodyThroughProxy() {
        stubBody = "{\"object\":\"customer\",\"id\":\"cus_123\"}";
        var task = task(httpProxy(PASSWORD));

        var customer = assertTimeoutPreemptively(
            Duration.ofSeconds(50),
            () -> stripe(task, "http://api.stripe.test", 0).customers().create(CustomerCreateParams.builder().setName("John Doe").setEmail("john@example.com").build())
        );

        assertThat(customer.getId(), is("cus_123"));
        var post = seen.stream().filter(s -> s.authenticated() && s.requestLine().startsWith("POST ")).toList();
        assertThat(post, hasSize(1));
        assertThat(post.getFirst().headers().get("content-type"), startsWith("application/x-www-form-urlencoded"));
        assertThat(post.getFirst().headers().get("content-type").toLowerCase(Locale.ROOT), containsString("charset=utf-8"));
        assertThat(post.getFirst().body(), allOf(containsString("name=John+Doe"), containsString("email=john%40example.com")));
    }

    @Test
    void shouldAnswer407ThenSendAuthenticatedRequest() throws Exception {
        var task = task(httpProxy(PASSWORD));

        var balance = assertTimeoutPreemptively(
            Duration.ofSeconds(50),
            () -> stripe(task, "http://api.stripe.test", 0).balance().retrieve()
        );

        assertThat(balance.getAvailable(), hasSize(1));
        assertThat(balance.getAvailable().getFirst().getAmount(), is(100L));
        assertThat(seen.stream().filter(s -> !s.authenticated()).count(), is(1L));
        var authenticated = seen.stream().filter(Seen::authenticated).toList();
        assertThat(authenticated, hasSize(1));
        assertThat(authenticated.getFirst().requestLine(), startsWith("GET http://api.stripe.test/v1/balance"));
        assertThat(authenticated.getFirst().headers().get("user-agent"), startsWith("Stripe/"));
        assertThat(authenticated.getFirst().headers(), hasKey("x-stripe-client-user-agent"));
        assertThat(authenticated.getFirst().headers().get("authorization"), is("Bearer " + API_KEY));
    }

    @Test
    void shouldSendBasicCredentialsOnConnectForHttpsTarget() {
        var task = task(httpProxy(PASSWORD));

        // the proxy closes the tunnel once authenticated, so the call itself fails
        assertTimeoutPreemptively(
            Duration.ofSeconds(50),
            () -> assertThrows(ApiConnectionException.class, () -> stripe(task, null, 0).balance().retrieve())
        );

        assertThat(seen, not(empty()));
        assertThat(seen.stream().allMatch(s -> s.requestLine().startsWith("CONNECT api.stripe.com:443")), is(true));
        assertThat(seen.stream().anyMatch(Seen::authenticated), is(true));
    }

    @Test
    void shouldFailOnWrongProxyCredentialsWithoutLeakingSecrets() {
        var task = task(httpProxy("wrong-password"));

        var thrown = assertTimeoutPreemptively(
            Duration.ofSeconds(50),
            () -> assertThrows(ApiConnectionException.class, () -> stripe(task, "http://api.stripe.test", 0).balance().retrieve())
        );

        assertThat(thrown.getMessage(), containsString("Proxy authentication failed (407)"));
        assertThat(thrown.getMessage(), containsString("127.0.0.1:" + server.getLocalPort()));
        assertThat(thrown.getMessage(), not(containsString("wrong-password")));
        assertThat(thrown.getMessage(), not(containsString(API_KEY)));
        assertThat(seen.stream().noneMatch(Seen::authenticated), is(true));
    }

    @Test
    void shouldSurfaceStripeApiErrorsUnchanged() {
        stubStatus = 404;
        stubBody = "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"No such customer: 'cus_x'\",\"code\":\"resource_missing\"}}";
        var task = task(httpProxy(PASSWORD));

        var thrown = assertTimeoutPreemptively(
            Duration.ofSeconds(50),
            () -> assertThrows(InvalidRequestException.class, () -> stripe(task, "http://api.stripe.test", 0).customers().retrieve("cus_x"))
        );

        assertThat(thrown.getStatusCode(), is(404));
        assertThat(thrown.getMessage(), containsString("No such customer"));
    }

    @Test
    void shouldFailWithApiConnectionExceptionWhenProxyRefusesConnections() throws Exception {
        int closedPort;
        try (var s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = s.getLocalPort();
        }
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(closedPort))
            .build();
        var task = task(proxy);

        var thrown = assertTimeoutPreemptively(
            Duration.ofSeconds(50),
            () -> assertThrows(ApiConnectionException.class, () -> stripe(task, "http://api.stripe.test", 1).balance().retrieve())
        );

        assertThat(thrown.getMessage(), containsString("127.0.0.1:" + closedPort));
        assertThat(thrown.getCause(), instanceOf(ConnectException.class));
    }

    @Test
    void shouldRejectSocksType() {
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.SOCKS))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(server.getLocalPort()))
            .build();

        var e = assertThrows(IllegalArgumentException.class, () -> task(proxy).client(runContextFactory.of(Map.of())));

        assertThat(e.getMessage(), containsString("Only HTTP proxies are supported"));
        assertThat(seen, empty());
    }

    @Test
    void shouldRejectDirectTypeWithAddress() {
        var proxy = ProxyConfiguration.builder()
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(3128))
            .build();

        var e = assertThrows(IllegalArgumentException.class, () -> task(proxy).client(runContextFactory.of(Map.of())));

        assertThat(e.getMessage(), containsString("proxy.type is DIRECT"));
    }

    @Test
    void shouldRejectMissingPort() {
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .build();

        var e = assertThrows(IllegalArgumentException.class, () -> task(proxy).client(runContextFactory.of(Map.of())));

        assertThat(e.getMessage(), containsString("proxy.port"));
    }

    @Test
    void shouldUseDefaultClientWithoutProxy() throws Exception {
        assertThat(task(null).client(runContextFactory.of(Map.of())), notNullValue());
    }
}
