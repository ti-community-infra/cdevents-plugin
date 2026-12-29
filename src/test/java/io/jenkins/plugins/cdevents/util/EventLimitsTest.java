/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import hudson.model.BooleanParameterValue;
import hudson.model.ParameterValue;
import hudson.model.ParametersAction;
import hudson.model.Run;
import hudson.model.StringParameterValue;
import io.cloudevents.core.v03.CloudEventBuilder;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EventLimitsTest {
    @Test
    void preservesSmallValuesAndOnlyTruncatesAtCodePointBoundaries() {
        String exact = "🙂".repeat(1024);
        assertEquals(exact, EventLimits.field(exact));
        String clipped = EventLimits.field(exact + "x");
        assertTrue(clipped.endsWith("[truncated]"));
        assertFalse(clipped.contains("�"));
        assertTrue(clipped.getBytes(UTF_8).length <= 4096);
        assertEquals("a".repeat(8192), EventLimits.error("a".repeat(8192)));
    }

    @Test
    void sensitiveValuesAreNeverExpandedAndEscapedParametersFit() throws Exception {
        ParameterValue secret = mock(ParameterValue.class);
        when(secret.isSensitive()).thenReturn(true);
        String escaped = "\u0001".repeat(4096);
        ParametersAction action = new ParametersAction(secret, new StringParameterValue("A", "keep"),
                new StringParameterValue("B", escaped), new StringParameterValue("C", escaped));
        Map<String, String> params = EventLimits.parameters(action);
        assertEquals("keep", params.get("A"));
        assertTrue(new ObjectMapper().writeValueAsBytes(params).length <= 32768);
        verify(secret, never()).buildEnvironment(any(Run.class), any());
    }

    @Test
    void preservesSimpleStepArgumentsButStopsOnHugeOrRecursiveInputs() {
        Map<String, Object> small = Map.of("nested", List.of(1, "hello", true));
        assertEquals(small, EventLimits.arguments(small));
        Map<String, Object> fallback = Map.of("truncated", true);
        assertEquals(fallback, EventLimits.arguments(Map.of("large", "a".repeat(1024 * 1024))));
        assertEquals(fallback, EventLimits.arguments(Map.of("escaped", "\u0001".repeat(4096))));
        assertEquals(fallback, EventLimits.arguments(Map.of("many", java.util.Collections.nCopies(10000, "x"))));
        Map<String, Object> cycle = new HashMap<>();
        cycle.put("loop", cycle);
        assertEquals(fallback, EventLimits.arguments(cycle));
    }

    @Test
    void structuredLimitIncludesTheCloudEventEnvelope() {
        byte[] payload = new byte[256 * 1024];
        var event = new CloudEventBuilder().withId("test").withSource(URI.create("job/test/1/"))
                .withType("test").withData("application/octet-stream", payload).build();
        assertThrows(IOException.class, () -> BoundedJson.structured(event));
    }

    @Test
    void avoidsEnvironmentHooksAndKeepsLiteralScalarValues() throws Exception {
        ParameterValue custom = mock(ParameterValue.class);
        when(custom.getName()).thenReturn("CUSTOM");
        ParametersAction params = new ParametersAction(custom, new BooleanParameterValue("FLAG", true),
                new StringParameterValue("TEXT", "${BUILD_NUMBER}"));
        assertEquals(Map.of("FLAG", "true", "TEXT", "${BUILD_NUMBER}"), EventLimits.parameters(params));
        verify(custom, never()).buildEnvironment(any(Run.class), any());
        verify(custom, never()).getValue();
    }

    @Test
    void preservesSdkArrayFormatsWithinTheEncodedBudget() throws Exception {
        ObjectMapper sdk = new dev.cdevents.config.CustomObjectMapper().customConfiguration();
        Map<String, Object> args = Map.of("nested", List.of(new byte[]{1, 2, 3}, "a🙂".toCharArray(),
                new int[]{4, 5}, new boolean[]{true}, 'z'));
        assertEquals(sdk.writeValueAsString(args), sdk.writeValueAsString(EventLimits.arguments(args)));
        Map<String, Object> fallback = Map.of("truncated", true);
        assertEquals(fallback, EventLimits.arguments(Map.of("bytes", new byte[12288])));
        assertEquals(fallback, EventLimits.arguments(Map.of("chars", new char[8192])));
        assertEquals(fallback, EventLimits.arguments(Map.of("bytes", new byte[1024 * 1024])));
        assertEquals(fallback, EventLimits.arguments(Map.of("chars", new char[1024 * 1024])));
    }
}
