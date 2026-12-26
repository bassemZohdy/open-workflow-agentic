package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.client.ClientResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Lets the engine read the answer of a service that has succeeded, but sent nothing or a text. The engine expects JSON and
 * would fail the step, although the service has done its work, and a {@code retry} would let it do that again. The result of
 * the step is {@code null} without content, and otherwise the text.
 *
 * <p>It also reads the JSON answers itself. The reader of Quarkus asks the request for its context, and another thread clears
 * that as soon as the answer is there. When that happened in between, the reader failed with a NullPointerException, and with
 * it a step whose service had done its work.
 */
final class ReadableAnswers implements ClientResponseFilter, ReaderInterceptor {

    private final ObjectMapper json;

    ReadableAnswers(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public Object aroundReadFrom(ReaderInterceptorContext answer) throws IOException {
        if (answer.getType() == String.class || !isJson(answer.getMediaType())) {
            return answer.proceed();
        }
        byte[] content = answer.getInputStream().readAllBytes();
        if (content.length == 0) {
            return null;
        }
        try {
            return json.readValue(content, json.constructType(answer.getGenericType()));
        } catch (JsonParseException invalid) {
            throw new WebApplicationException(invalid, Response.Status.OK); // as the reader of Quarkus does
        }
    }

    private static boolean isJson(MediaType type) {
        if (type == null) {
            return false;
        }
        String subtype = type.getSubtype().toLowerCase(Locale.ROOT);
        return subtype.endsWith("+json") || subtype.equals("json") && type.getType().equalsIgnoreCase("application");
    }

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
        byte[] readable = content.length == 0 ? "null".getBytes(StandardCharsets.UTF_8)
                : json.writeValueAsBytes(new String(content, charset(type)));
        response.getHeaders().putSingle(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON);
        response.getHeaders().remove(HttpHeaders.CONTENT_LENGTH);
        response.setEntityStream(new ByteArrayInputStream(readable));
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
