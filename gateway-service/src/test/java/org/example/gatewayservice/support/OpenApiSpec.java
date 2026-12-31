package org.example.gatewayservice.support;

import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.util.AntPathMatcher;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The committed {@code openapi.yaml}, to compare it with what the gateway really answers. */
public final class OpenApiSpec {

    public static final Path FILE = Path.of("openapi.yaml");

    /** Nobody is left to read this answer, so the spec doesn't mention it. */
    private static final int CLIENT_CLOSED_REQUEST = 499;

    private OpenApiSpec() {
    }

    /**
     * The status of the answer is listed for its endpoint. Error answers are described by hand in annotations, so
     * generating the spec doesn't prove that they are right.
     */
    public static ResultMatcher statusIsDocumented() throws IOException {
        Map<String, Map<String, Map<String, Map<String, ?>>>> paths =
                new Yaml().<Map<String, Map<String, Map<String, Map<String, Map<String, ?>>>>>>load(
                        Files.readString(FILE)).get("paths");
        AntPathMatcher matcher = new AntPathMatcher();

        return result -> {
            int status = result.getResponse().getStatus();
            if (status == CLIENT_CLOSED_REQUEST) return;

            String method = result.getRequest().getMethod().toLowerCase();
            String path = paths.keySet().stream()
                    .filter(template -> matcher.match(template, result.getRequest().getRequestURI()))
                    .findFirst().orElseThrow();

            assertThat(paths.get(path).get(method).get("responses").keySet())
                    .as("documented answers of %s %s", method, path)
                    .contains(Integer.toString(status));
        };
    }
}
