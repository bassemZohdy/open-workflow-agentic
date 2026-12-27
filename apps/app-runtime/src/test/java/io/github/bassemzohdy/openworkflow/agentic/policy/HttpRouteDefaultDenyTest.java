package io.github.bassemzohdy.openworkflow.agentic.policy;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.NoCallerGate;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.ext.web.Route;
import io.vertx.ext.web.Router;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import java.io.File;
import java.lang.reflect.Method;
import java.net.JarURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * WP-103 default deny on HTTP. {@code CallerGate} answers 401 to a request without a caller, before its body is read, also
 * for a resource that forgets to ask. The routes of the product are found by scanning the classpath, so a new one is
 * tested the day it is added.
 */
@QuarkusTest
class HttpRouteDefaultDenyTest {

    /** The product classes that the gate leaves alone. A new one needs a reason, and a test of what it does instead. */
    private static final Set<String> WITHOUT_GATE = Set.of(
            "AgentResource", // Checks its callers itself, which the test of all routes shows.
            "DevLifecycleResource"); // 404 unless agentic.dev.lifecycle-probes=true, which must never be set in a deployment.

    /** What extensions answer without a caller, below /q. See docs/identity.md, section 2. */
    private static final Set<String> BESIDES_RESOURCES = Set.of("/health", "/health/live", "/health/ready", "/health/started",
            "/health/well", "/health/group", "/health/group/", "/health-ui", "/metrics", "/metrics/");

    /** Product classes that could not be loaded for inspection; the test fails if there is any. */
    private static final List<String> UNLOADABLE = new ArrayList<>();

    private static final String ROOT = "io/github/bassemzohdy/openworkflow/agentic";

    /** A resource whose author forgot that it needs a caller. */
    @Path("/test/forgetful")
    public static class Forgetful {

        static final AtomicInteger RUNS = new AtomicInteger();

        @GET
        public String read() {
            RUNS.incrementAndGet();
            return "secret";
        }

        @POST
        public String write(Map<String, Object> body) {
            RUNS.incrementAndGet();
            return "written";
        }
    }

    @Inject
    Router router;

    @Test
    void aResourceThatForgetsItsCallerDoesNotRunWithoutOne() {
        given().when().get("/test/forgetful").then().statusCode(401).header("WWW-Authenticate", notNullValue())
                .contentType("application/problem+json");
        given().contentType("application/json").body("{}").when().post("/test/forgetful").then().statusCode(401);
        given().header("Authorization", "Bearer nonsense").when().get("/test/forgetful").then().statusCode(503); // No issuer here.
        given().header("X-Tenant", "t").header("X-Subject", "s").when().get("/test/forgetful").then().statusCode(401);
        assertEquals(0, Forgetful.RUNS.get());
    }

    @Test
    void everyRouteRefusesAnAnonymousCallerBeforeItReadsTheBody() throws Exception {
        List<String> routes = routes(classes());
        assertEquals(List.of(), UNLOADABLE, "classes that could not be inspected for routes");
        assertTrue(routes.size() >= 10, () -> "route discovery found too few routes: " + routes);
        List<String> failures = new ArrayList<>();
        for (String route : routes) {
            String[] parts = route.split(" ", 3);
            if (parts[1].startsWith("/dev/lifecycle/")) {
                continue;
            }
            int status = given().redirects().follow(false).contentType(parts[2]).body("{")
                    .when().request(parts[0], parts[1]).statusCode();
            if (status != 401) {
                failures.add(parts[0] + " " + parts[1] + " -> " + status);
            }
        }
        assertEquals(List.of(), failures, "routes that answer an anonymous caller with anything but 401");
    }

    @Test
    void onlyKnownClassesAreWithoutTheGate() throws Exception {
        assertEquals(WITHOUT_GATE, classes().stream().filter(type -> type.isAnnotationPresent(NoCallerGate.class))
                .map(Class::getSimpleName).collect(Collectors.toSet()));
    }

    /** The gate is only for resources. An extension can open other routes, and one that is new here has to be looked at. */
    @Test
    void besidesTheResourcesOnlyHealthAndMetricsAnswer() {
        Set<String> found = new TreeSet<>();
        for (Route route : router.getRoutes()) {
            if (route.getSubRouter() == null) {
                assertTrue(route.getPath() == null || route.getPath().equals("/"), () -> "a new route: " + route);
            } else {
                route.getSubRouter().getRoutes().forEach(sub -> found.add(sub.getPath()));
            }
        }
        assertEquals(new TreeSet<>(BESIDES_RESOURCES), found);
    }

    /** "VERB /path" for every resource method, path parameters replaced by a plausible value. */
    static List<String> routes(List<Class<?>> types) {
        Set<String> found = new TreeSet<>();
        for (Class<?> type : types) {
            Path base = type.getAnnotation(Path.class);
            if (base == null) {
                continue;
            }
            for (Method m : type.getMethods()) { // public, including inherited
                String verb = verb(m);
                if (verb == null) {
                    continue;
                }
                Path sub = m.getAnnotation(Path.class);
                String path = "/" + trim(base.value()) + (sub == null ? "" : "/" + trim(sub.value()));
                found.add(verb + " " + path.replaceAll("/+", "/").replaceAll("\\{[^}/]+\\}", "01ARZ3NDEKTSV4RRFFQ69G5FAV")
                        + " " + consumes(type, m));
            }
        }
        return new ArrayList<>(found);
    }

    /** The media type the route consumes: the method's {@code @Consumes}, else the class's, else JSON. */
    private static String consumes(Class<?> type, Method m) {
        jakarta.ws.rs.Consumes declared = m.getAnnotation(jakarta.ws.rs.Consumes.class);
        if (declared == null) {
            declared = type.getAnnotation(jakarta.ws.rs.Consumes.class);
        }
        if (declared == null || declared.value().length == 0 || declared.value()[0].contains("*")) {
            return "application/json";
        }
        return declared.value()[0];
    }

    private static String trim(String s) {
        return s.replaceAll("^/+|/+$", "");
    }

    /** The HTTP method of a resource method: any annotation meta-annotated with {@code @HttpMethod} (custom ones too). */
    private static String verb(Method m) {
        for (java.lang.annotation.Annotation a : m.getAnnotations()) {
            jakarta.ws.rs.HttpMethod http = a.annotationType().getAnnotation(jakarta.ws.rs.HttpMethod.class);
            if (http != null) {
                return http.value();
            }
        }
        return null;
    }

    /** All resources of the product. */
    static List<Class<?>> classes() throws Exception {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        List<String> names = new ArrayList<>();
        Enumeration<URL> roots = loader.getResources(ROOT);
        while (roots.hasMoreElements()) {
            URL url = roots.nextElement();
            if ("jar".equals(url.getProtocol())) {
                try (var jar = ((JarURLConnection) url.openConnection()).getJarFile()) {
                    jar.stream().map(e -> e.getName()).filter(n -> n.endsWith(".class") && n.startsWith(ROOT))
                            .forEach(names::add);
                }
            } else {
                File dir = new File(url.toURI());
                String prefix = dir.getAbsolutePath();
                try (var walk = java.nio.file.Files.walk(dir.toPath())) {
                    walk.filter(p -> p.toString().endsWith(".class")).forEach(p -> names.add(
                            ROOT + p.toAbsolutePath().toString().substring(prefix.length()).replace(File.separatorChar, '/')));
                }
            }
        }
        List<Class<?>> out = new ArrayList<>();
        for (String name : names) {
            String cn = name.substring(0, name.length() - 6).replace('/', '.');
            if (cn.contains("$") && !cn.matches(".*\\$[A-Za-z].*")) {
                continue;
            }
            try {
                Class<?> c = Class.forName(cn, false, loader);
                java.security.CodeSource source = c.getProtectionDomain().getCodeSource();
                boolean testOnly = source != null && source.getLocation() != null
                        && source.getLocation().getPath().contains("test-classes");
                if (!testOnly && c.isAnnotationPresent(Path.class)) {
                    out.add(c);
                }
            } catch (Throwable unloadable) {
                // a class that cannot be inspected may hide a route: it must be visible, never silently skipped
                UNLOADABLE.add(cn + " (" + unloadable.getClass().getSimpleName() + ")");
            }
        }
        return out;
    }
}
