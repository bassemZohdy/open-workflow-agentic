package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.client.ClientResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * Lets the engine read the answer of a service that has succeeded, but sent nothing or a text. The engine expects JSON and
 * would fail the step, although the service has done its work, and a {@code retry} would let it do that again. The result of
 * the step is {@code null} without content, and otherwise the text.
 */
final class ReadableAnswers implements ClientResponseFilter {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public void filter(ClientRequestContext request, ClientResponseContext response) throws IOException {
        if (response.getStatus() < 200 || response.getStatus() > 299) {
            return;
        }
        MediaType type = response.getMediaType();
        if (type != null && !type.getType().equalsIgnoreCase("text") && response.getStatus() != 204 && response.getLength() != 0) {
            return;
        }
        byte[] content;
        try (InputStream stream = response.hasEntity() ? response.getEntityStream() : InputStream.nullInputStream()) {
            content = stream.readAllBytes();
        }
        if (content.length > 0 && type == null) {
            response.setEntityStream(new ByteArrayInputStream(content)); // The engine has to say what it makes of it.
            return;
        }
        byte[] json = content.length == 0 ? "null".getBytes(StandardCharsets.UTF_8)
                : JSON.writeValueAsBytes(new String(content, charset(type)));
        response.getHeaders().putSingle(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON);
        response.getHeaders().remove(HttpHeaders.CONTENT_LENGTH);
        response.setEntityStream(new ByteArrayInputStream(json));
    }

    private static Charset charset(MediaType type) {
        String name = type.getParameters().get(MediaType.CHARSET_PARAMETER);
        try {
            return name == null ? StandardCharsets.UTF_8 : Charset.forName(name);
        } catch (IllegalArgumentException unknown) {
            return StandardCharsets.UTF_8;
        }
    }
}
