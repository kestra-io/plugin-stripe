package io.kestra.plugin.stripe;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;

/**
 * Common interface for Stripe plugin tasks using Stripe Java SDK.
 */
public interface StripeInterface {
    /**
     * Stripe API key (secret).
     */
    @Schema(
        title = "Stripe API Key",
        description = "Secret key for authenticating with Stripe. Starts with 'sk_' for live/test keys."
    )
    @NotNull
    @PluginProperty(secret = true, group = "main")
    Property<String> getApiKey();

    @Schema(
        title = "Proxy configuration",
        description = """
            Routes all Stripe API calls through this HTTP proxy. Set `type: HTTP` together with `address` and `port`; \
            leaving `type` at its default `DIRECT` with an `address` set is rejected, and `SOCKS` is not supported. \
            `username` and `password` are sent as Basic `Proxy-Authorization`, including for HTTPS tunnels; render them from secrets. \
            Without this property, calls go directly to Stripe. Has no effect on `webhook.HandleEvent`, which makes no network call."""
    )
    @PluginProperty(group = "connection")
    ProxyConfiguration getProxy();
}
