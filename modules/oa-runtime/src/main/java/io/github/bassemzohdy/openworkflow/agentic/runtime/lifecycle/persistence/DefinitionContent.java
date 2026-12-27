package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.api.WorkflowWriter;
import io.serverlessworkflow.api.types.Workflow;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** What a workflow definition says. Comments, the format and the order of keys do not count. */
record DefinitionContent(String json, String digest) {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** Only ASCII, because a text can hold half of a character, which would be another one after it was stored. */
    private static final ObjectWriter SORTED = JSON.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .with(JsonWriteFeature.ESCAPE_NON_ASCII);

    static DefinitionContent of(Workflow workflow) {
        try {
            String json = SORTED.writeValueAsString(JSON.readValue(
                    WorkflowWriter.workflowAsString(workflow, WorkflowFormat.JSON), Object.class));
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8));
            return new DefinitionContent(json, HexFormat.of().formatHex(digest));
        } catch (IOException unwritable) {
            throw new UncheckedIOException("the content of a workflow definition cannot be written", unwritable);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", impossible);
        }
    }

    /** Another version of the SDK can write the same definition differently. So the recorded text is read and written again. */
    boolean saysTheSameAs(String recorded) {
        try {
            return json.equals(recorded) || equals(of(WorkflowReader.noValidation().read(recorded, WorkflowFormat.JSON)));
        } catch (IOException | RuntimeException unreadable) {
            return false;
        }
    }
}
