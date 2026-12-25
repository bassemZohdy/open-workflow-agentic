package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class RequestLimitsTest {

    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private long now = Long.MAX_VALUE - 5; // The clock of the machine can go over its end.

    private RequestLimits limits(int perCaller, int perTenant, int burstSeconds) {
        return new RequestLimits(perCaller, perTenant, burstSeconds, metrics, () -> now);
    }

    private static void take(RequestLimits limits, String tenant, String subject, int times) {
        for (int i = 0; i < times; i++) {
            assertEquals(Duration.ZERO, limits.take(tenant, subject), tenant + " " + subject + " " + i);
        }
    }

    private double refused(String limit) {
        return metrics.get("agentic.requests.refused").tag("limit", limit).counter().count();
    }

    @Test
    void aCallerHasAShareThatFillsUpAgain() {
        var limits = limits(10, 1_000, 2);
        take(limits, "t", "ann", 20);
        assertEquals(Duration.ofMillis(100), limits.take("t", "ann"));
        assertEquals(1, refused("caller"));
        take(limits, "t", "bob", 20);
        take(limits, "u", "ann", 20); // Another tenant's Ann is somebody else.
        now += Duration.ofMillis(60).toNanos();
        assertEquals(Duration.ofMillis(40), limits.take("t", "ann"), "what was refused did not count");
        now += Duration.ofMillis(41).toNanos();
        take(limits, "t", "ann", 1);
        for (Duration quiet : new Duration[] {Duration.ofSeconds(30), Duration.ofHours(1)}) {
            now += quiet.toNanos();
            take(limits, "t", "ann", 20);
            assertEquals(Duration.ofMillis(100), limits.take("t", "ann"), "it does not grow over the burst");
        }
        assertEquals(0, refused("tenant"));
    }

    @Test
    void theCallersOfATenantShareItsLimitAndOtherTenantsDoNot() {
        var limits = limits(10, 15, 1);
        take(limits, "t", "ann", 10);
        take(limits, "t", "bob", 5);
        assertEquals(Duration.ofNanos(66_666_667), limits.take("t", "bob"));
        assertEquals(1, refused("tenant"));
        take(limits, "u", "bob", 10);
        now += Duration.ofMillis(200).toNanos(); // 3 more for the tenant, and Bob's own 5 are still there.
        take(limits, "t", "bob", 3);
        assertEquals(2, refused("tenant") + (limits.take("t", "bob").isZero() ? 0 : 1));
    }

    @Test
    void zeroMeansNoLimit() {
        take(limits(0, 0, 1), "t", "ann", 10_000);
        var limits = limits(0, 5, 1);
        take(limits, "t", "ann", 5);
        assertEquals(Duration.ofMillis(200), limits.take("t", "ann"));
        limits = limits(5, 0, 1);
        take(limits, "t", "ann", 5);
        assertEquals(Duration.ofMillis(200), limits.take("t", "ann"));
    }

    @Test
    void callersThatCameLongAgoAreForgotten() {
        var limits = limits(1, 100, 100);
        for (int i = 0; i < 50; i++) {
            take(limits, "t", "caller-" + i, 1);
        }
        take(limits, "t", "busy", 100);
        assertEquals(52, limits.size());
        now += Duration.ofSeconds(61).toNanos();
        take(limits, "t", "ann", 1);
        assertEquals(3, limits.size(), "the tenant, Ann, and the one whose share is not full yet");
        take(limits, "t", "busy", 61);
        assertEquals(Duration.ofSeconds(1), limits.take("t", "busy"));
    }

    @Test
    void settingsThatCannotWorkAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> limits(-1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> limits(1, -1, 1));
        assertThrows(IllegalArgumentException.class, () -> limits(1, 1, 0));
    }
}
