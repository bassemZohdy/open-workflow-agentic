package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class ServiceCallsGaugesTest {

    /**
     * The registry keeps a gauge without keeping what it watches. So the gauge of an earlier application in the same process
     * showed the calls of that one, and was no longer exported once that was gone.
     */
    @Test
    void theGaugesWatchTheNewestApplication() {
        MeterRegistry shared = new CompositeMeterRegistry();
        application(shared);
        Map<String, Gauge> earlier = gauges(shared);
        application(shared);
        Map<String, Gauge> now = gauges(shared);
        assertEquals(3, now.size(), now.toString());
        assertEquals(earlier.keySet(), now.keySet());
        now.forEach((name, gauge) -> assertNotSame(earlier.get(name), gauge, name));
    }

    private static Map<String, Gauge> gauges(MeterRegistry metrics) {
        return metrics.getMeters().stream().filter(Gauge.class::isInstance).map(Gauge.class::cast)
                .collect(Collectors.toMap(gauge -> gauge.getId().getName(), gauge -> gauge));
    }

    private static void application(MeterRegistry metrics) {
        new ServiceCalls(new ServiceCallSettings() {
            @Override
            public int maxConcurrentPerService() {
                return 1;
            }

            @Override
            public int maxConcurrent() {
                return 1;
            }

            @Override
            public int maxWaiting() {
                return 1;
            }

            @Override
            public Optional<List<URI>> sendTraceparentTo() {
                return Optional.empty();
            }
        }, null, null, null, null, new ObjectMapper(), metrics, null, null);
    }
}
