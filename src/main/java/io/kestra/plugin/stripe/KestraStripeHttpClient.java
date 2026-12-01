package io.kestra.plugin.stripe;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.StripeException;
import com.stripe.net.HttpClient;
import com.stripe.net.HttpHeaders;
import com.stripe.net.StripeRequest;
import com.stripe.net.StripeResponse;

import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.http.client.configurations.TimeoutConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;

/**
 * Stripe SDK transport backed by Kestra's core HTTP client, so that proxy authentication
 * (including HTTPS CONNECT) works without the JVM-global {@code Authenticator} used by the SDK default.
 */
class KestraStripeHttpClient extends HttpClient {
    private static final int HTTP_PROXY_AUTH_REQUIRED = 407;

    private final RunContext runContext;
    private final ProxyConfiguration proxy;
    private final String proxyLocation;

    KestraStripeHttpClient(RunContext runContext, ProxyConfiguration proxy, String proxyLocation) {
        this.runContext = runContext;
        this.proxy = proxy;
        this.proxyLocation = proxyLocation;
    }

    @Override
    public StripeResponse request(StripeRequest request) throws StripeException {
        var configuration = HttpConfiguration.builder()
            .proxy(proxy)
            .allowFailed(Property.ofValue(true))
            .logs(new HttpConfiguration.LoggingType[0])
            .timeout(timeouts(request))
            .build();

        var body = new AtomicReference<String>();
        try (var client = new io.kestra.core.http.client.HttpClient(runContext, configuration)) {
            var response = client.request(toKestraRequest(request), httpResponse ->
            {
                try (var stream = httpResponse.getBody()) {
                    body.set(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });

            var code = response.getStatus().getCode();
            if (code == HTTP_PROXY_AUTH_REQUIRED) {
                throw new ApiConnectionException(
                    "Proxy authentication failed (407) at " + proxyLocation + " - check proxy.username and proxy.password"
                );
            }

            return new StripeResponse(code, HttpHeaders.of(response.getHeaders().map()), body.get() == null ? "" : body.get());
        } catch (StripeException e) {
            throw e;
        } catch (Exception e) {
            // Stripe only retries when the direct cause is a ConnectException/SocketTimeoutException, so unwrap Kestra's wrappers.
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            throw new ApiConnectionException(
                "Could not reach Stripe through the proxy " + proxyLocation + ": " + root.getMessage(),
                root
            );
        }
    }

    private static TimeoutConfiguration timeouts(StripeRequest request) {
        var builder = TimeoutConfiguration.builder();
        var connect = request.options().getConnectTimeout();
        if (connect != null && connect > 0) {
            builder.connectTimeout(Property.ofValue(Duration.ofMillis(connect)));
        }
        var read = request.options().getReadTimeout();
        if (read != null && read > 0) {
            builder.readIdleTimeout(Property.ofValue(Duration.ofMillis(read)));
        }
        return builder.build();
    }

    private static HttpRequest toKestraRequest(StripeRequest request) throws ApiConnectionException {
        URI uri;
        try {
            uri = request.url().toURI();
        } catch (URISyntaxException e) {
            throw new ApiConnectionException("Invalid Stripe URL: " + e.getMessage(), e);
        }

        var builder = HttpRequest.builder()
            .method(request.method().name())
            .uri(uri);

        request.headers().map().forEach((name, values) ->
        {
            // the request body carries its own content type; avoid sending it twice
            if (!"content-type".equalsIgnoreCase(name) && !"content-length".equalsIgnoreCase(name)) {
                values.forEach(value -> builder.addHeader(name, value));
            }
        });
        builder.addHeader("User-Agent", buildUserAgentString(request));
        builder.addHeader("X-Stripe-Client-User-Agent", buildXStripeClientUserAgentString());

        var content = request.content();
        if (content != null) {
            // Apache's ContentType.create rejects parameters, so the charset must be passed separately.
            var parsed = content.contentType().split(";");
            var charset = StandardCharsets.UTF_8;
            for (var parameter : parsed) {
                var keyValue = parameter.trim().split("=", 2);
                if (keyValue.length == 2 && "charset".equalsIgnoreCase(keyValue[0])) {
                    charset = Charset.forName(keyValue[1].trim());
                }
            }
            builder.body(
                HttpRequest.ByteArrayRequestBody.builder()
                    .contentType(parsed[0].trim())
                    .charset(charset)
                    .content(content.byteArrayContent())
                    .build()
            );
        }

        return builder.build();
    }
}
