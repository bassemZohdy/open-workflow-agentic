package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.quarkiverse.flow.persistence.common.hashing.QuarkusHashFactory;
import io.quarkiverse.flow.persistence.jpa.HashItemConverter;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.serverlessworkflow.impl.persistence.hashing.HashIndex;
import io.serverlessworkflow.impl.persistence.hashing.HashMappingCoordinator;
import io.serverlessworkflow.impl.persistence.hashing.HashMappingInfo;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.sql.DataSource;

/**
 * Stores each larger value of a workflow once. The records of its steps refer to it (docs/lifecycle.md, section 12.1).
 *
 * <p>The pinned module keeps in memory which values are stored. It inserts a value twice, and the duplicate key fails the
 * checkpoint, in two cases:
 * <ul>
 *   <li>A step has the value twice, for example as its output and as the context that it exports.
 *   <li>Two parallel steps have it and end at the same time. The module notes a value as stored only after the commit, and
 *       with the commit the next checkpoint of the workflow can begin.
 * </ul>
 */
@ApplicationScoped
public class WriteOnceHashFactory extends QuarkusHashFactory {

    @Inject
    DataSource dataSource;

    @Inject
    HashItemConverter keys;

    @Override
    public HashMappingCoordinator mapCoordinator(Function<String, Map<String, Map<HashIndex, byte[]>>> stored,
                                                 Consumer<Map<String, List<HashMappingInfo>>> insert) {
        return super.mapCoordinator(stored, this::insertMissing);
    }

    /**
     * Runs in the writer's transaction, just before the commit. The module inserts with the entity manager, which has given
     * its connection back by then. It would get another one and keep it, and the pool logs a warning about that each time.
     */
    private void insertMissing(Map<String, List<HashMappingInfo>> values) {
        if (values.isEmpty()) {
            return;
        }
        try (var c = dataSource.getConnection();
             var insert = c.prepareStatement("insert into hashmappinginfoentity (id, instance, key, data) values (?, ?, ?, ?) "
                     + "on conflict (id) do nothing")) {
            for (var ofWorkflow : values.entrySet()) {
                for (HashMappingInfo value : ofWorkflow.getValue()) {
                    insert.setString(1, value.index().toString());
                    insert.setString(2, ofWorkflow.getKey());
                    insert.setBytes(3, keys.convertToDatabaseColumn(value.item()));
                    insert.setBytes(4, value.bytes());
                    insert.addBatch();
                }
            }
            insert.executeBatch();
        } catch (SQLException | RuntimeException failure) {
            // The container only logs what is thrown here, and would commit the checkpoint without its values.
            QuarkusTransaction.setRollbackOnly();
            throw new StoreUnavailableException("the larger values of the workflow could not be stored", failure);
        }
    }
}
