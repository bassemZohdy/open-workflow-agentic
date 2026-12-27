package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Starts and approved calls together leave a quarter of the connections to all others. The pools never connect. */
class StartAdmissionTest {

    private static AgroalDataSource pool(int connections) throws SQLException {
        var configuration = new AgroalDataSourceConfigurationSupplier();
        configuration.connectionPoolConfiguration().maxSize(connections).connectionFactoryConfiguration()
                .connectionProviderClass(org.postgresql.Driver.class).jdbcUrl("jdbc:postgresql://localhost:1/none");
        return AgroalDataSource.from(configuration);
    }

    @ParameterizedTest(name = "{0} connections, {1} held by calls, limit {2}: {3} starts")
    @CsvSource({"50, 0, 4, 4", "50, 25, 4, 4", "50, 25, 49, 13", "50, 0, 49, 38", "8, 4, 4, 2", "4, 2, 4, 1", "2, 0, 4, 1"})
    void startsTakeWhatTheCallsLeave(int connections, int held, int limit, int places) throws Exception {
        try (var pool = pool(connections)) {
            assertEquals(places, new StartAdmission(limit, pool, held).capacity());
        }
    }

    @ParameterizedTest
    @CsvSource({"1, 0", "2, 1", "8, 6"})
    void aPoolThatIsTooSmallIsRefused(int connections, int held) throws Exception {
        try (var pool = pool(connections)) {
            var refused = assertThrows(IllegalArgumentException.class, () -> new StartAdmission(4, pool, held));
            assertTrue(refused.getMessage().contains("connections"), refused.getMessage());
        }
    }

    @Test
    void withoutAPoolTheLimitHolds() {
        assertEquals(4, new StartAdmission(4).capacity());
    }
}
