package org.openphc.cce.intelligence.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openphc.cce.intelligence.config.IntelligenceProperties;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link RetryOverrideCheck} spots a retryOverride that lets one delivery outlive the stale limit. */
class RetryOverrideCheckTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private RetryOverrideCheck check;

    @BeforeEach
    void setUp() {
        // Defaults: 5 s connect + 10 s read per call, 30 min stale limit.
        check = new RetryOverrideCheck(new IntelligenceProperties());
    }

    @Test
    @DisplayName("no override, or a small one, stays well inside the stale limit")
    void withinLimit() {
        assertThat(check.outlivesStaleLimit(null)).isFalse();
        assertThat(check.outlivesStaleLimit(MAPPER.readTree("{\"retryOverride\":{\"maxAttempts\":5,\"intervalMs\":3000}}")))
                .isFalse();
    }

    @Test
    @DisplayName("an override that can run 30 min or more is flagged")
    void outlivesLimit() {
        // 100 calls x 15 s = 25 min, plus 99 x 5 s pauses = 33 min.
        assertThat(check.outlivesStaleLimit(MAPPER.readTree("{\"retryOverride\":{\"maxAttempts\":100,\"intervalMs\":5000}}")))
                .isTrue();
        // 2 calls x 15 s, plus a 1 h pause.
        assertThat(check.outlivesStaleLimit(MAPPER.readTree("{\"retryOverride\":{\"maxAttempts\":2,\"intervalMs\":3600000}}")))
                .isTrue();
    }

    @Test
    @DisplayName("a malformed override is only reported, never thrown")
    void malformedOverrideDoesNotThrow() {
        check.warnIfOutlivesStaleLimit("a", MAPPER.readTree("{\"retryOverride\":{\"maxAttempts\":{\"x\":1}}}"));
    }

    @Test
    @DisplayName("a long per-adaptor timeoutMs counts too")
    void longTimeoutOutlivesLimit() {
        // 3 calls x (5 s connect + 11 min read), plus 2 x 2 s pauses: over 33 min.
        assertThat(check.outlivesStaleLimit(MAPPER.readTree("{\"timeoutMs\":660000}"))).isTrue();
    }
}
