package io.kestra.plugin.stripe;

import java.net.Proxy;

import com.stripe.StripeClient;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;

import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;

/**
 * Abstract base class for Stripe tasks using the Stripe Java SDK.
 */
@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractStripe extends Task implements StripeInterface {
    /**
     * Stripe API key (secret).
     */
    @NotNull
    @PluginProperty(secret = true, group = "main")
    @ToString.Exclude
    protected Property<String> apiKey;

    @PluginProperty(group = "connection")
    protected ProxyConfiguration proxy;

    /**
     * Returns a configured Stripe client.
     */
    protected StripeClient client(RunContext runContext) throws IllegalVariableEvaluationException {
        return client(runContext, null, null);
    }

    // apiBase and maxNetworkRetries let tests target a local stub with deterministic retries; null keeps the SDK defaults.
    StripeClient client(RunContext runContext, String apiBase, Integer maxNetworkRetries) throws IllegalVariableEvaluationException {
        var rApiKey = runContext.render(this.apiKey)
            .as(String.class)
            .orElseThrow(() -> new IllegalArgumentException("Stripe API key is required"));

        var proxyLocation = validatedProxyLocation(runContext);
        if (proxyLocation == null && apiBase == null && maxNetworkRetries == null) {
            return new StripeClient(rApiKey);
        }

        var builder = StripeClient.builder().setApiKey(rApiKey);
        if (proxyLocation != null) {
            builder.setHttpClient(new KestraStripeHttpClient(runContext, proxy, proxyLocation));
        }
        if (apiBase != null) {
            builder.setApiBase(apiBase);
        }
        if (maxNetworkRetries != null) {
            builder.setMaxNetworkRetries(maxNetworkRetries);
        }
        return builder.build();
    }

    /**
     * Returns {@code host:port} of the configured proxy, or null when no proxy applies.
     */
    private String validatedProxyLocation(RunContext runContext) throws IllegalVariableEvaluationException {
        if (proxy == null) {
            return null;
        }

        var rType = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
        var rAddress = runContext.render(proxy.getAddress()).as(String.class).orElse(null);
        var hasAddress = rAddress != null && !rAddress.isBlank();

        if (!hasAddress) {
            return null;
        }
        if (rType == Proxy.Type.DIRECT) {
            throw new IllegalArgumentException("proxy.address is set but proxy.type is DIRECT, so the proxy would be bypassed. Set 'proxy.type: HTTP'.");
        }
        if (rType == Proxy.Type.SOCKS) {
            throw new IllegalArgumentException("Only HTTP proxies are supported (proxy.type: SOCKS). Use 'proxy.type: HTTP'.");
        }

        var rPort = runContext.render(proxy.getPort()).as(Integer.class)
            .orElseThrow(() -> new IllegalArgumentException("A proxy port is required when a proxy address is set (proxy.port)."));
        return rAddress + ":" + rPort;
    }
}
