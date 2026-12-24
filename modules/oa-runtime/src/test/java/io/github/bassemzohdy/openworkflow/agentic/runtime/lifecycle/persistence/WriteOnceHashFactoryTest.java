package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkiverse.flow.persistence.jpa.HashMappingInfoEntity;
import io.serverlessworkflow.impl.persistence.hashing.DefaultHashFactory;
import io.serverlessworkflow.impl.persistence.hashing.HashItem;
import io.serverlessworkflow.impl.persistence.hashing.HashMappingCoordinator;
import io.serverlessworkflow.impl.persistence.hashing.HashMappingInfo;
import jakarta.persistence.EntityManager;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** SharedValuesTest does the same with the engine and PostgreSQL. */
class WriteOnceHashFactoryTest {
    private static final byte[] VALUE = new byte[200];
    private static final HashItem KEY = new DefaultHashFactory().fromData(VALUE).orElseThrow();

    private final WriteOnceHashFactory factory = new WriteOnceHashFactory();
    private final Map<String, HashMappingInfoEntity> stored = new HashMap<>();

    @BeforeEach
    void theDatabase() {
        factory.entities = (EntityManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {EntityManager.class}, (proxy, method, arguments) -> stored.get((String) arguments[1]));
    }

    private HashMappingCoordinator checkpoint() {
        return factory.mapCoordinator(workflow -> Map.of(), values -> values.forEach(this::insert));
    }

    private void insert(String workflow, List<HashMappingInfo> values) {
        for (HashMappingInfo value : values) {
            assertEquals(null, stored.put(value.index().toString(),
                    new HashMappingInfoEntity(value.index(), workflow, value.item(), value.bytes())), "duplicate key");
        }
    }

    @Test
    void aStepCanHaveAValueTwice() {
        var checkpoint = checkpoint();
        var output = checkpoint.calculateIndex("one", KEY, VALUE);
        assertEquals(output, checkpoint.calculateIndex("one", KEY, VALUE));
        checkpoint.persist();
        assertEquals(1, stored.size());
    }

    @Test
    void theNextCheckpointCanBeginBeforeTheFirstOneIsKnownToBeCommitted() {
        var first = checkpoint();
        var value = first.calculateIndex("one", KEY, VALUE);
        first.persist();
        var next = checkpoint();
        assertEquals(value, next.calculateIndex("one", KEY, VALUE));
        next.persist();
        first.afterCommit();
        next.afterCommit();
        assertEquals(1, stored.size());
    }

    @Test
    void theNextCheckpointStoresWhatAFailedOneDidNot() {
        var failed = checkpoint();
        var value = failed.calculateIndex("one", KEY, VALUE);
        failed.persist();
        stored.clear();
        failed.afterRollback();
        var next = checkpoint();
        assertEquals(value, next.calculateIndex("one", KEY, VALUE));
        next.persist();
        assertTrue(stored.containsKey(value.toString()));
    }

    @Test
    void eachWorkflowStoresItsOwnValues() {
        var checkpoint = checkpoint();
        checkpoint.calculateIndex("one", KEY, VALUE);
        checkpoint.calculateIndex("two", KEY, VALUE);
        checkpoint.persist();
        assertEquals(List.of("one", "two"), stored.values().stream().map(HashMappingInfoEntity::getInstance).sorted().toList());
    }
}
