package io.kestra.plugin.stripe.customer;

import java.util.ArrayList;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;

import com.stripe.StripeClient;
import com.stripe.net.HttpClient;
import com.stripe.net.HttpHeaders;
import com.stripe.net.StripeRequest;
import com.stripe.net.StripeResponse;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.plugin.stripe.AbstractStripeTest;

import jakarta.inject.Inject;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

@KestraTest
class ListTest extends AbstractStripeTest {

    @Inject
    private RunContextFactory runContextFactory;

    @Test
    @DisabledIf(
        value = "canNotBeEnabled",
        disabledReason = "Needs Stripe API key to work"
    )
    void testListCustomers() throws Exception {
        RunContext runContext = runContextFactory.of();

        // Create a temporary customer to ensure at least one exists
        Create createTask = Create.builder()
            .apiKey(Property.ofValue(getApiKey()))
            .name(Property.ofValue("Temp List User"))
            .email(Property.ofValue("templist@example.com"))
            .build();

        Create.Output created = createTask.run(runContext);
        assertThat(created.getCustomerId(), is(notNullValue()));

        // List customers
        List listTask = List.builder()
            .apiKey(Property.ofValue(getApiKey()))
            .limit(Property.ofValue(5))
            .build();

        List.Output output = listTask.run(runContext);

        assertThat(output.getCustomers(), is(notNullValue()));
        assertThat(output.getCustomers().isEmpty(), is(false));
        assertThat(output.getTotalCount(), greaterThan(0));

        // Optionally, check that the recently created customer is in the list
        boolean found = output.getCustomers().stream()
            .anyMatch(c -> c.get("id").equals(created.getCustomerId()));
        assertThat(found, is(true));
    }

    @Test
    @DisabledIf(
        value = "canNotBeEnabled",
        disabledReason = "Needs Stripe API key to work"
    )
    void testListCustomersWithEmailFilter() throws Exception {
        RunContext runContext = runContextFactory.of();

        // Create a customer with a unique email
        String uniqueEmail = "filtertest+" + System.currentTimeMillis() + "@example.com";
        Create createTask = Create.builder()
            .apiKey(Property.ofValue(getApiKey()))
            .name(Property.ofValue("Filter Test User"))
            .email(Property.ofValue(uniqueEmail))
            .build();

        Create.Output created = createTask.run(runContext);
        assertThat(created.getCustomerId(), is(notNullValue()));

        // List customers filtered by email
        List listTask = List.builder()
            .apiKey(Property.ofValue(getApiKey()))
            .email(Property.ofValue(uniqueEmail))
            .build();

        List.Output output = listTask.run(runContext);

        assertThat(output.getCustomers(), is(notNullValue()));
        assertThat(output.getCustomers().size(), is(1));
        Map<String, Object> customer = output.getCustomers().get(0);
        assertThat(customer.get("email"), is(uniqueEmail));
    }

    @Test
    void shouldListCustomersFromCollectionPayloadOffline() throws Exception {
        var runContext = runContextFactory.of();
        var recordedUrls = new ArrayList<String>();
        var responseJson = """
            {
              "object": "list",
              "url": "/v1/customers",
              "has_more": false,
              "data": [
                {
                  "id": "cus_123",
                  "object": "customer",
                  "email": "alice@example.com",
                  "name": "Alice",
                  "created": 1700000000,
                  "metadata": {
                    "tier": "pro"
                  }
                },
                {
                  "id": "cus_456",
                  "object": "customer",
                  "email": "bob@example.com",
                  "name": "Bob",
                  "created": 1700000001
                }
              ]
            }
            """;

        var task = StubbedList.builder()
            .apiKey(Property.ofValue("sk_test_offline"))
            .limit(Property.ofValue(5))
            .email(Property.ofValue("alice@example.com"))
            .httpClient(stubClient(responseJson, recordedUrls))
            .build();

        var output = task.run(runContext);

        assertThat(recordedUrls, hasSize(1));
        assertThat(recordedUrls.getFirst(), allOf(containsString("limit=5"), containsString("email=alice%40example.com")));
        assertThat(output.getTotalCount(), is(2));
        assertThat(output.getCustomers(), hasSize(2));
        assertThat(output.getCustomers().get(0).get("id"), is("cus_123"));
        assertThat(output.getCustomers().get(0).get("email"), is("alice@example.com"));
        assertThat(output.getCustomers().get(0).get("name"), is("Alice"));
        assertThat(output.getCustomers().get(0).get("metadata"), is(Map.of("tier", "pro")));
        assertThat(output.getCustomers().get(1).get("id"), is("cus_456"));
    }

    @Test
    void shouldReturnEmptyListWhenNoCustomersReturnedOffline() throws Exception {
        var runContext = runContextFactory.of();
        var responseJson = """
            {
              "object": "list",
              "url": "/v1/customers",
              "has_more": false,
              "data": []
            }
            """;

        var task = StubbedList.builder()
            .apiKey(Property.ofValue("sk_test_offline"))
            .httpClient(stubClient(responseJson, new ArrayList<>()))
            .build();

        var output = task.run(runContext);

        assertThat(output.getTotalCount(), is(0));
        assertThat(output.getCustomers(), is(empty()));
    }

    private static HttpClient stubClient(String responseJson, java.util.List<String> recordedUrls) {
        return new HttpClient() {
            @Override
            public StripeResponse request(StripeRequest request) {
                recordedUrls.add(request.url().toString());
                return new StripeResponse(200, HttpHeaders.of(Map.of()), responseJson);
            }
        };
    }

    @SuperBuilder
    @NoArgsConstructor
    public static class StubbedList extends List {
        private HttpClient httpClient;

        @Override
        protected StripeClient client(RunContext runContext) {
            return StripeClient.builder()
                .setApiKey("sk_test_offline")
                .setHttpClient(httpClient)
                .setMaxNetworkRetries(0)
                .build();
        }
    }
}
