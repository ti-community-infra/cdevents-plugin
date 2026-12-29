/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import hudson.model.FreeStyleBuild;
import io.cloudevents.CloudEvent;
import io.jenkins.plugins.cdevents.CDEventsGlobalConfig;
import io.jenkins.plugins.cdevents.EventHandler;
import io.jenkins.plugins.cdevents.models.StageModel;
import io.jenkins.plugins.cdevents.sinks.SyslogSink;
import org.jenkinsci.plugins.workflow.actions.ArgumentsAction;
import org.jenkinsci.plugins.workflow.actions.LogAction;
import org.jenkinsci.plugins.workflow.cps.nodes.StepEndNode;
import org.jenkinsci.plugins.workflow.flow.FlowExecution;
import org.jenkinsci.plugins.workflow.flow.FlowExecutionOwner;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.log.FileLogStorage;
import org.jenkinsci.plugins.workflow.log.LogStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StepLogCaptureTest {
    @TempDir
    Path directory;
    private final StepLogCapture.StorageListener listener = new StepLogCapture.StorageListener();

    @Test
    void lateEventsNeverReopenClosedStorage() {
        FlowNode parent = mock(FlowNode.class, RETURNS_DEEP_STUBS);
        FlowExecution execution = parent.getExecution();
        FlowExecutionOwner owner = execution.getOwner();
        doReturn(mock(LogAction.class)).when(parent).getAction(LogAction.class);
        FileLogStorage storage = mock(FileLogStorage.class);
        try (MockedStatic<LogStorage> lookup = mockStatic(LogStorage.class);
             StepLogCapture logs = StepLogCapture.tryOpen()) {
            lookup.when(() -> LogStorage.of(owner)).thenReturn(storage);
            listener.onResumed(execution);
            listener.onCompleted(execution);
            lookup.clearInvocations();
            StageModel stage = new StageModel();
            logs.capture(parent, stage);
            when(execution.isComplete()).thenReturn(true);
            listener.onRunning(execution);
            logs.capture(parent, stage);
            assertNull(stage.getLog());
            lookup.verifyNoInteractions();
            verifyNoInteractions(storage);
        }
    }

    @Test
    void neverOpensAnUnknownLogBackend() {
        FlowNode parent = mock(FlowNode.class, RETURNS_DEEP_STUBS);
        FlowExecutionOwner owner = parent.getExecution().getOwner();
        LogAction action = mock(LogAction.class);
        doReturn(action).when(parent).getAction(LogAction.class);
        LogStorage other = mock(LogStorage.class);
        try (MockedStatic<LogStorage> lookup = mockStatic(LogStorage.class);
             StepLogCapture logs = StepLogCapture.tryOpen()) {
            lookup.when(() -> LogStorage.of(owner)).thenReturn(other);
            listener.onRunning(parent.getExecution());
            StageModel stage = new StageModel();
            logs.capture(parent, stage);
            assertNull(stage.getLog());
        }
        verify(action, never()).getLogText();
        verify(other, never()).stepLog(any(), anyBoolean());
    }

    @Test
    void boundsConcurrentLargeLogsThroughDeliveryAndReleasesSlots() throws Exception {
        // Use the real workflow-api storage, including its index, with a sparse file.
        Path file = directory.resolve("log");
        try (RandomAccessFile log = new RandomAccessFile(file.toFile(), "rw")) {
            log.seek(60L * 1024 * 1024 - 65536);
            log.writeBytes("x".repeat(65532) + "END\n");
        }
        Files.writeString(directory.resolve("log-index"), "0 7\n");
        LogStorage storage = spy(FileLogStorage.forFile(file.toFile()));
        FlowNode parent = mock(FlowNode.class, RETURNS_DEEP_STUBS);
        when(parent.getId()).thenReturn("7");
        FlowExecutionOwner owner = parent.getExecution().getOwner();
        doReturn(mock(FlowExecutionOwner.Executable.class)).when(owner).getExecutable();
        LogAction action = mock(LogAction.class);
        doReturn(action).when(parent).getAction(LogAction.class);
        doReturn(null).when(parent).getAction(ArgumentsAction.class);
        StepEndNode end = completedStep(parent);
        try (MockedStatic<LogStorage> lookup = mockStatic(LogStorage.class)) {
            lookup.when(() -> LogStorage.of(owner)).thenReturn(storage);
            listener.onRunning(parent.getExecution());
        }

        // No delivery can finish until all events, including those without logs,
        // have reached the sink. This also detects blocking admission.
        int count = 16;
        CyclicBarrier atSink = new CyclicBarrier(count);
        ExecutorService pool = Executors.newFixedThreadPool(count);
        List<Future<Boolean>> deliveries = new ArrayList<>();
        boolean streaming = FileLogStorage.class.getResource("FileLogStorage$StreamingStepLog.class") != null;
        try {
            for (int i = 0; i < count; i++) {
                deliveries.add(pool.submit(() -> deliver(end, atSink)));
            }
            int withLogs = 0;
            for (Future<Boolean> result : deliveries) {
                if (result.get(30, TimeUnit.SECONDS)) {
                    withLogs++;
                }
            }
            assertEquals(streaming ? 4 : 0, withLogs);
            verify(storage, times(withLogs)).stepLog(parent, true);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(streaming, deliver(end, new CyclicBarrier(1)));
        listener.onCompleted(parent.getExecution());
        verify(action, never()).getLogText();
    }

    private StepEndNode completedStep(FlowNode parent) throws Exception {
        StepEndNode end = mock(StepEndNode.class, RETURNS_DEEP_STUBS);
        when(end.getDisplayName()).thenReturn("compile");
        when(end.getUrl()).thenReturn("job/test/1/7/");
        when(end.getParents()).thenReturn(List.of(parent));
        when(end.getError()).thenReturn(null);
        FreeStyleBuild run = mock(FreeStyleBuild.class, RETURNS_DEEP_STUBS);
        when(run.getParent().getFullDisplayName()).thenReturn("test");
        when(run.getId()).thenReturn("1");
        when(run.getUrl()).thenReturn("job/test/1/");
        when(end.getExecution().getOwner().getExecutable()).thenReturn(run);
        return end;
    }

    private boolean deliver(StepEndNode end, CyclicBarrier atSink) throws Exception {
        try (MockedStatic<CDEventsGlobalConfig> config = mockStatic(CDEventsGlobalConfig.class, RETURNS_DEEP_STUBS);
             MockedConstruction<SyslogSink> sinks = mockConstruction(SyslogSink.class, (sink, context) ->
                     doAnswer(invocation -> {
                         atSink.await(20, TimeUnit.SECONDS);
                         return null;
                     }).when(sink).sendCloudEvent(any()))) {
            config.when(() -> CDEventsGlobalConfig.get().getSinkType()).thenReturn("syslog");
            EventHandler.captureEvent(end);
            assertFalse(atSink.isBroken());
            ArgumentCaptor<CloudEvent> sent = ArgumentCaptor.forClass(CloudEvent.class);
            verify(sinks.constructed().get(0)).sendCloudEvent(sent.capture());
            JsonNode data = new ObjectMapper().readTree(sent.getValue().getData().toBytes()).path("customData");
            assertEquals("compile", data.path("stageName").asText());
            if (!data.hasNonNull("log")) {
                return false;
            }
            String log = data.path("log").asText();
            assertEquals(65536, log.length());
            assertTrue(log.startsWith("[truncated]\n"));
            assertTrue(log.endsWith("END\n"));
            return true;
        }
    }

    @Test
    void skipsOversizedOrMissingIndexesBeforeAskingStorageToScan() throws Exception {
        Path log = Files.writeString(directory.resolve("custom-log"), "done");
        Path index = directory.resolve("custom-log-index");
        FileLogStorage storage = spy((FileLogStorage) FileLogStorage.forFile(log.toFile()));
        FlowNode parent = mock(FlowNode.class, RETURNS_DEEP_STUBS);
        when(parent.getId()).thenReturn("7");
        FlowExecution execution = parent.getExecution();
        FlowExecutionOwner owner = execution.getOwner();
        doReturn(mock(FlowExecutionOwner.Executable.class)).when(owner).getExecutable();
        doReturn(mock(LogAction.class)).when(parent).getAction(LogAction.class);
        try (MockedStatic<LogStorage> lookup = mockStatic(LogStorage.class);
             StepLogCapture logs = StepLogCapture.tryOpen()) {
            lookup.when(() -> LogStorage.of(owner)).thenReturn(storage);
            listener.onRunning(execution);
            StageModel stage = new StageModel();
            logs.capture(parent, stage);
            try (RandomAccessFile file = new RandomAccessFile(index.toFile(), "rw")) {
                file.setLength(128 * 1024 + 1);
            }
            logs.capture(parent, stage);
            verify(storage, never()).stepLog(any(), anyBoolean());
            assertNull(stage.getLog());
            Files.writeString(index, "0 7\n");
            logs.capture(parent, stage);
            boolean streaming = FileLogStorage.class.getResource("FileLogStorage$StreamingStepLog.class") != null;
            assertEquals(streaming ? "done" : null, stage.getLog());
        } finally {
            listener.onCompleted(execution);
        }
    }

    @Test
    void readsOnlyOneParentAndKeepsItsOwnArgumentsAtFanIn() {
        StepEndNode end = mock(StepEndNode.class);
        List<FlowNode> parents = new ArrayList<>();
        for (int i = 0; i < 128; i++) {
            parents.add(mock(FlowNode.class));
        }
        FlowNode last = parents.get(127);
        ArgumentsAction arguments = mock(ArgumentsAction.class);
        doReturn(arguments).when(last).getAction(ArgumentsAction.class);
        doReturn(java.util.Map.of("label", "last")).when(arguments).getArguments();
        when(end.getParents()).thenReturn(parents);
        StepLogCapture logs = mock(StepLogCapture.class);
        StageModel stage = ModelBuilder.buildTaskModel(end, logs);
        assertEquals("last", stage.getArguments().get("label"));
        verify(logs).capture(last, stage);
        verifyNoMoreInteractions(logs);
        verifyNoInteractions(parents.get(0));
    }

    @Test
    void prefersOneLogBearingParentOverEmptyOrArgumentsOnlyParents() {
        StepEndNode end = mock(StepEndNode.class);
        FlowNode first = mock(FlowNode.class);
        FlowNode second = mock(FlowNode.class);
        FlowNode empty = mock(FlowNode.class);
        ArgumentsAction firstArgs = mock(ArgumentsAction.class);
        doReturn(java.util.Map.of("label", "first")).when(firstArgs).getArguments();
        doReturn(firstArgs).when(first).getAction(ArgumentsAction.class);
        doReturn(mock(LogAction.class)).when(first).getAction(LogAction.class);
        doReturn(mock(ArgumentsAction.class)).when(second).getAction(ArgumentsAction.class);
        when(end.getParents()).thenReturn(List.of(first, second, empty));
        StepLogCapture logs = mock(StepLogCapture.class);
        StageModel stage = ModelBuilder.buildTaskModel(end, logs);
        assertEquals(java.util.Map.of("label", "first"), stage.getArguments());
        verify(logs).capture(first, stage);
        verifyNoMoreInteractions(logs);
    }

    @Test
    void boundsParentSearchEvenWhenNoBranchHasOutput() {
        StepEndNode end = mock(StepEndNode.class);
        FlowNode outside = mock(FlowNode.class);
        FlowNode empty = mock(FlowNode.class);
        List<FlowNode> parents = new ArrayList<>();
        parents.add(outside);
        parents.addAll(java.util.Collections.nCopies(8, empty));
        when(end.getParents()).thenReturn(parents);
        StepLogCapture logs = mock(StepLogCapture.class);
        ModelBuilder.buildTaskModel(end, logs);
        verifyNoInteractions(outside, logs);
    }

    @Test
    void stopsAtTheEighthParentWithoutTraversingTheFullList() {
        StepEndNode end = mock(StepEndNode.class);
        FlowNode parent = mock(FlowNode.class);
        doReturn(mock(LogAction.class)).when(parent).getAction(LogAction.class);
        when(end.getParents()).thenReturn(new java.util.AbstractList<FlowNode>() {
            @Override public int size() {
                return 100_000;
            }

            @Override public FlowNode get(int index) {
                assertTrue(index >= size() - 8, "read outside parent search limit");
                return index == size() - 8 ? parent : null;
            }
        });
        StepLogCapture logs = mock(StepLogCapture.class);
        StageModel stage = ModelBuilder.buildTaskModel(end, logs);
        verify(logs).capture(parent, stage);
        verifyNoMoreInteractions(logs);
    }
}
