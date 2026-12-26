package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The reader of Quarkus can fail with a good answer, so JSON must not get to it. */
class ReadableAnswersTest {

    private static final String OTHER_READER = "read by Quarkus";

    private static Object read(String type, Class<?> as, String content) throws Exception {
        var answer = (ReaderInterceptorContext) Proxy.newProxyInstance(ReadableAnswersTest.class.getClassLoader(),
                new Class<?>[] {ReaderInterceptorContext.class}, (proxy, method, arguments) -> switch (method.getName()) {
                    case "getType", "getGenericType" -> as;
                    case "getMediaType" -> type == null ? null : MediaType.valueOf(type);
                    case "getInputStream" -> new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
                    case "proceed" -> OTHER_READER;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        return new ReadableAnswers(new ObjectMapper()).aroundReadFrom(answer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "application/json;charset=UTF-8", "Application/JSON", "application/problem+json"})
    void readsJsonItself(String type) throws Exception {
        assertEquals(Map.of("orders", List.of(1, "zwölf")), read(type, Object.class, "{\"orders\":[1,\"zwölf\"]}"));
        assertNull(read(type, Object.class, "null"));
        assertNull(read(type, Object.class, ""));
    }

    @Test
    void saysThatAnAnswerIsNotJson() {
        var failure = assertThrows(WebApplicationException.class, () -> read("application/json", Object.class, "<html>"));
        assertEquals(200, failure.getResponse().getStatus());
        assertInstanceOf(JsonParseException.class, failure.getCause());
    }

    @Test
    void leavesTheRestToTheOtherReaders() throws Exception {
        assertEquals(OTHER_READER, read("application/xml", Object.class, "<a/>"));
        assertEquals(OTHER_READER, read(null, Object.class, "{}"));
        assertEquals(OTHER_READER, read("application/json", String.class, "{}"));
    }
}
