package com.dtsx.astra.cli.unit.core.mixins;

import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.sdk.exception.AuthenticationException;
import lombok.val;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static com.dtsx.astra.cli.core.mixins.LongRunningOptionsMixin.awaitGenericStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class LongRunningOptionsMixinTest {
    @UseTestCtx
    private TestCliContext ctx;

    private final List<String> events = new ArrayList<>();

    private Supplier<String> statuses(Object... results) {
        val queue = new ArrayList<>(List.of(results));

        return () -> {
            events.add("fetch");
            val next = queue.removeFirst();

            if (next instanceof RuntimeException e) {
                throw e;
            }
            return (String) next;
        };
    }

    private Duration await(Supplier<String> fetch, boolean renews) {
        return awaitGenericStatus(ctx.get(), "thing", "ACTIVE", fetch, () -> { events.add("renew"); return renews; }, (s) -> s, Duration.ofSeconds(30));
    }

    @Test
    void a_refused_token_is_renewed_and_the_initial_status_check_is_retried_once() {
        val result = await(statuses(new AuthenticationException("HTTP_UNAUTHORIZED"), "ACTIVE"), true);

        assertThat(result).isEqualTo(Duration.ZERO);
        assertThat(events).containsExactly("fetch", "renew", "fetch");
    }

    @Test
    void a_refused_token_while_polling_is_renewed_and_the_check_is_retried_once() {
        val result = await(statuses("PENDING", new AuthenticationException("HTTP_UNAUTHORIZED"), "ACTIVE"), true);

        assertThat(result).isNotNull();
        assertThat(events).containsExactly("fetch", "fetch", "renew", "fetch");
    }

    @Test
    void a_second_refusal_after_renewing_is_rethrown() {
        val second = new AuthenticationException("still refused");

        assertThatThrownBy(() -> await(statuses(new AuthenticationException("HTTP_UNAUTHORIZED"), second), true))
            .isSameAs(second);
        assertThat(events).containsExactly("fetch", "renew", "fetch");
    }

    @Test
    void a_refusal_is_rethrown_without_a_retry_when_the_token_cannot_be_renewed() {
        val refused = new AuthenticationException("HTTP_UNAUTHORIZED");

        assertThatThrownBy(() -> await(statuses(refused), false))
            .isSameAs(refused);
        assertThat(events).containsExactly("fetch", "renew");
    }

    @Test
    void other_failures_are_not_retried_or_renewed() {
        val failure = new IllegalStateException("boom");

        assertThatThrownBy(() -> await(statuses(failure), true))
            .isSameAs(failure);
        assertThat(events).containsExactly("fetch");
    }
}
