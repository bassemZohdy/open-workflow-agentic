package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.quarkiverse.flow.persistence.common.hashing.QuarkusHashFactory;
import io.quarkiverse.flow.persistence.jpa.HashMappingInfoEntity;
import io.serverlessworkflow.impl.persistence.hashing.HashIndex;
import io.serverlessworkflow.impl.persistence.hashing.HashMappingCoordinator;
import io.serverlessworkflow.impl.persistence.hashing.HashMappingInfo;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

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
    EntityManager entities;

    @Override
    public HashMappingCoordinator mapCoordinator(Function<String, Map<String, Map<HashIndex, byte[]>>> stored,
                                                 Consumer<Map<String, List<HashMappingInfo>>> insert) {
        return super.mapCoordinator(stored, values -> {
            Map<String, List<HashMappingInfo>> missing = new HashMap<>();
            values.forEach((workflow, ofWorkflow) -> missing.put(workflow, missing(ofWorkflow)));
            insert.accept(missing);
        });
    }

    /** Runs in the writer's transaction, which has locked the workflow. So what an earlier checkpoint stored is visible. */
    private List<HashMappingInfo> missing(List<HashMappingInfo> values) {
        Map<String, HashMappingInfo> missing = new HashMap<>();
        for (HashMappingInfo value : values) {
            String id = value.index().toString();
            if (!missing.containsKey(id) && entities.find(HashMappingInfoEntity.class, id) == null) {
                missing.put(id, value);
            }
        }
        return List.copyOf(missing.values());
    }
}
