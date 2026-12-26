package org.asamk.signal.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.platform.commons.support.ReflectionSupport;

import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The JSON output calls the accessors of the records by reflection. In the native image that only works for methods
 * that are registered in the reachability metadata.
 */
class ReachabilityMetadataTest {

    private static final String METADATA = "/META-INF/native-image/org.asamk/signal-cli/reachability-metadata.json";

    @Test
    void registersAccessorsOfAllJsonRecords() throws Exception {
        final var entries = new ObjectMapper().readTree(getClass().getResourceAsStream(METADATA)).get("reflection");
        final var records = ReflectionSupport.findAllClassesInPackage(getClass().getPackageName(),
                Class::isRecord,
                _ -> true);
        assertFalse(records.isEmpty());

        final var missing = records.stream()
                .flatMap(record -> Arrays.stream(record.getRecordComponents()))
                .map(RecordComponent::getAccessor)
                .filter(accessor -> !isRegistered(entries, accessor))
                .toList();
        assertEquals(List.of(), missing);
    }

    private static boolean isRegistered(final JsonNode entries, final Method method) {
        for (final var entry : entries) {
            if (entry.get("type").asText().equals(method.getDeclaringClass().getName())) {
                final var methodNames = entry.path("methods").findValuesAsText("name");
                return entry.path("allDeclaredMethods").asBoolean() || methodNames.contains(method.getName());
            }
        }
        return false;
    }
}
