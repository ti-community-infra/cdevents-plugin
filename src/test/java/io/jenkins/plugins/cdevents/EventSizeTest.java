/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import hudson.model.FreeStyleBuild;
import hudson.model.ParametersAction;
import hudson.model.Result;
import hudson.model.StringParameterValue;
import hudson.model.TaskListener;
import io.cloudevents.CloudEvent;
import io.jenkins.plugins.cdevents.models.StageModel;
import io.jenkins.plugins.cdevents.util.BoundedJson;
import io.jenkins.plugins.cdevents.util.ModelBuilder;
import io.jenkins.plugins.cdevents.util.StepLogCapture;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.actions.ErrorAction;
import org.jenkinsci.plugins.workflow.cps.nodes.StepEndNode;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EventSizeTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private FreeStyleBuild build() {
        FreeStyleBuild run = mock(FreeStyleBuild.class, RETURNS_DEEP_STUBS);
        when(run.getParent().getFullDisplayName()).thenReturn("test");
        when(run.getUrl()).thenReturn("job/test/1/");
        when(run.getNumber()).thenReturn(1);
        when(run.getId()).thenReturn("1");
        when(run.getQueueId()).thenReturn(1L);
        return run;
    }

    @Test
    void limitsErrorEvenWithoutStepLogs() throws Exception {
        StepEndNode step = mock(StepEndNode.class);
        when(step.getDisplayName()).thenReturn("compile");
        when(step.getUrl()).thenReturn("job/test/1/7/");
        when(step.getParents()).thenReturn(List.of());
        ErrorAction error = mock(ErrorAction.class);
        when(error.getDisplayName()).thenReturn("failed " + "🙂".repeat(1024 * 1024));
        when(step.getError()).thenReturn(error);
        CloudEvent event = BuildCDEvent.buildTaskRunFinishedModel(build(), step);
        JsonNode subject = mapper.readTree(event.getData().toBytes()).path("subject");
        String message = subject.path("content").path("errors").asText();
        assertTrue(message.startsWith("failed "));
        assertTrue(message.endsWith("[truncated]"));
        assertFalse(message.contains("�"));
        assertTrue(message.getBytes(UTF_8).length <= 8192);
    }

    @Test
    void limitsParameterValuesAndTheWholeMap() throws Exception {
        FreeStyleBuild run = build();
        doReturn(null).when(run).getResult();
        String value = "x".repeat(64 * 1024);
        ParametersAction parameters = new ParametersAction(java.util.stream.IntStream.range(0, 20)
                .mapToObj(i -> new StringParameterValue("P" + i, value)).toArray(StringParameterValue[]::new));
        doReturn(parameters).when(run).getAction(ParametersAction.class);
        Jenkins jenkins = mock(Jenkins.class);
        Authentication auth = mock(Authentication.class);
        when(auth.getCredentials()).thenReturn("test");
        try (MockedStatic<Jenkins> js = mockStatic(Jenkins.class)) {
            js.when(Jenkins::get).thenReturn(jenkins);
            js.when(Jenkins::getAuthentication2).thenReturn(auth);
            CloudEvent event = BuildCDEvent.buildPipelineRunStartedModel(run, TaskListener.NULL);
            JsonNode params = mapper.readTree(event.getData().toBytes()).at("/customData/build/parameters");
            assertTrue(params.path("P0").asText().endsWith("[truncated]"));
            assertTrue(params.path("P0").asText().getBytes(UTF_8).length <= 4096);
            assertTrue(mapper.writeValueAsBytes(params).length <= 32768);
        }
    }

    @Test
    void fallsBackToMetadataWhenJsonEscapesExpandTheLog() throws Exception {
        StageModel stage = new StageModel();
        stage.setStageName("compile");
        stage.setStageNodeUrl("job/test/1/7/");
        stage.setLog("\u0001".repeat(65536));
        stage.setArguments(Map.of("label", "agent"));
        StepEndNode end = mock(StepEndNode.class);
        ErrorAction failure = mock(ErrorAction.class);
        when(failure.getDisplayName()).thenReturn("step failed");
        when(end.getError()).thenReturn(failure);
        try (MockedStatic<ModelBuilder> models = mockStatic(ModelBuilder.class)) {
            models.when(() -> ModelBuilder.buildTaskModel(eq(end), any(StepLogCapture.class))).thenReturn(stage);
            CloudEvent event = BuildCDEvent.buildTaskRunFinishedModel(build(), end);
            byte[] encoded = BoundedJson.structured(event);
            assertTrue(encoded.length <= 256 * 1024);
            JsonNode wire = mapper.readTree(encoded);
            assertEquals("0.3", wire.path("specversion").asText());
            assertEquals("1", wire.at("/data/subject/id").asText());
            assertEquals("ERROR", wire.at("/data/subject/content/outcome").asText());
            assertEquals("step failed", wire.at("/data/subject/content/errors").asText());
            assertEquals("compile", wire.at("/data/customData/stageName").asText());
            assertEquals("[truncated]", wire.at("/data/customData/log").asText());
            assertFalse(wire.path("data").path("customData").has("arguments"));
        }
    }

    @Test
    void readsOnlyBoundedScmParametersWithoutExpandingTheBuildEnvironment() throws Exception {
        FreeStyleBuild run = build();
        doReturn(Result.SUCCESS).when(run).getResult();
        doThrow(new AssertionError("must not expand the build environment")).when(run).getEnvironment(any());
        String template = "x".repeat(65536) + " report: ${BUILD_NUMBER} ".repeat(24);
        StringParameterValue sensitive = spy(new StringParameterValue("GIT_URL", "private"));
        doReturn(true).when(sensitive).isSensitive();
        ParametersAction params = new ParametersAction(sensitive, new StringParameterValue("GIT_BRANCH", "main"),
                new StringParameterValue("GIT_COMMIT", "abc"), new StringParameterValue("DATA", template));
        doReturn(params).when(run).getAction(ParametersAction.class);
        Jenkins jenkins = mock(Jenkins.class);
        when(jenkins.getRootUrl()).thenReturn("https://ci.example/");
        Authentication auth = mock(Authentication.class);
        when(auth.getCredentials()).thenReturn("test");
        try (MockedStatic<Jenkins> js = mockStatic(Jenkins.class)) {
            js.when(Jenkins::get).thenReturn(jenkins);
            js.when(Jenkins::getAuthentication2).thenReturn(auth);
            for (CloudEvent event : List.of(BuildCDEvent.buildPipelineRunStartedModel(run, TaskListener.NULL),
                    BuildCDEvent.buildPipelineRunFinishedModel(run, TaskListener.NULL))) {
                JsonNode build = mapper.readTree(event.getData().toBytes()).at("/customData/build");
                if (event.getType().contains(".started.")) {
                    assertFalse(build.hasNonNull("status"));
                } else {
                    assertEquals("SUCCESS", build.path("status").asText());
                }
                assertEquals("https://ci.example/job/test/1/", build.path("fullUrl").asText());
                assertEquals("main", build.at("/scmState/branch").asText());
                assertEquals("abc", build.at("/scmState/commit").asText());
                assertFalse(build.path("scmState").hasNonNull("url"));
                assertTrue(build.at("/parameters/DATA").asText().endsWith("[truncated]"));
            }
        }
    }

    @Test
    void delayedStartDoesNotReadTheCompletedRunsResultOrDuration() throws Exception {
        FreeStyleBuild run = build();
        doReturn(Result.FAILURE).when(run).getResult();
        doReturn(7500L).when(run).getDuration();
        doReturn(null).when(run).getAction(ParametersAction.class);
        try (MockedStatic<Jenkins> js = mockStatic(Jenkins.class)) {
            Jenkins jenkins = mock(Jenkins.class);
            Authentication auth = mock(Authentication.class);
            when(auth.getCredentials()).thenReturn("test");
            js.when(Jenkins::get).thenReturn(jenkins);
            js.when(Jenkins::getAuthentication2).thenReturn(auth);
            CloudEvent event = BuildCDEvent.buildPipelineRunStartedModel(run, TaskListener.NULL);
            JsonNode build = mapper.readTree(event.getData().toBytes()).at("/customData/build");
            assertFalse(build.hasNonNull("status"));
            assertEquals(0, build.path("duration").asLong());
            verify(run, never()).getResult();
            verify(run, never()).getDuration();
        }
    }

    @Test
    void reportsFailureFromCurrentResultWithoutWalkingHistory() throws Exception {
        FreeStyleBuild run = build();
        doReturn(Result.FAILURE).when(run).getResult();
        doReturn(7500L).when(run).getDuration();
        doReturn(null).when(run).getAction(ParametersAction.class);
        doThrow(new AssertionError("history lookup")).when(run).getBuildStatusSummary();
        try (MockedStatic<Jenkins> js = mockStatic(Jenkins.class)) {
            Jenkins jenkins = mock(Jenkins.class);
            Authentication auth = mock(Authentication.class);
            when(auth.getCredentials()).thenReturn("test");
            js.when(Jenkins::get).thenReturn(jenkins);
            js.when(Jenkins::getAuthentication2).thenReturn(auth);
            CloudEvent event = BuildCDEvent.buildPipelineRunFinishedModel(run, TaskListener.NULL);
            JsonNode data = mapper.readTree(event.getData().toBytes());
            assertEquals("FAILURE", data.at("/customData/build/status").asText());
            assertEquals(7500, data.at("/customData/build/duration").asLong());
            assertEquals("FAILURE", data.at("/subject/content/errors").asText());
            verify(run, never()).getPreviousBuild();
        }
    }

    @Test
    void finishedStepWithoutErrorIsSuccessful() throws Exception {
        StepEndNode end = mock(StepEndNode.class);
        when(end.getDisplayName()).thenReturn("compile");
        when(end.getUrl()).thenReturn("job/test/1/7/");
        CloudEvent event = BuildCDEvent.buildTaskRunFinishedModel(build(), end);
        JsonNode content = mapper.readTree(event.getData().toBytes()).at("/subject/content");
        assertEquals("SUCCESS", content.path("outcome").asText());
        assertTrue(content.path("errors").asText("").isEmpty());
    }

    @Test
    void sdkStillRejectsMissingRequiredTaskFields() {
        var task = new dev.cdevents.events.TaskRunFinishedCDEvent();
        task.setSource(java.net.URI.create("job/test/1/"));
        task.setSubjectId("1");
        assertFalse(dev.cdevents.CDEvents.validateCDEvent(task));
    }

    @Test
    void schemaValidationDoesNotRebuildMetaSchemasOnEveryTypeCheck() {
        var platform = java.lang.management.ManagementFactory.getThreadMXBean();
        org.junit.jupiter.api.Assumptions.assumeTrue(platform instanceof com.sun.management.ThreadMXBean);
        var allocations = (com.sun.management.ThreadMXBean) platform;
        org.junit.jupiter.api.Assumptions.assumeTrue(allocations.isThreadAllocatedMemorySupported()
                && allocations.isThreadAllocatedMemoryEnabled());
        var event = new dev.cdevents.events.TaskRunFinishedCDEvent();
        var source = java.net.URI.create("job/test/1/");
        event.setSource(source);
        event.setSubjectId("1");
        event.setSubjectTaskName("compile");
        event.setSubjectPipelineRunId("1");
        event.setSubjectPipelineRunSource(source);
        event.setSubjectOutcome(dev.cdevents.constants.CDEventConstants.Outcome.SUCCESS);
        event.setSubjectErrors("");
        event.setCustomDataContentType("application/json");
        event.setCustomData(new StageModel());
        // Warm class initialization and measure cumulative allocation, not elapsed
        // time or live heap. Allow ample headroom for coverage instrumentation.
        for (int i = 0; i < 20; i++) {
            assertTrue(dev.cdevents.CDEvents.validateCDEvent(event));
        }
        long id = Thread.currentThread().getId();
        long before = allocations.getThreadAllocatedBytes(id);
        for (int i = 0; i < 20; i++) {
            assertTrue(dev.cdevents.CDEvents.validateCDEvent(event));
        }
        long average = (allocations.getThreadAllocatedBytes(id) - before) / 20;
        assertTrue(average < 512 * 1024, "bytes allocated per validation: " + average);
    }
}
