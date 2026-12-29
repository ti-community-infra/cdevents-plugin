/**
 * Copyright FMR LLC <opensource@fidelity.com>
 * SPDX-License-Identifier: Apache-2.0
 */

package io.jenkins.plugins.cdevents;

import hudson.model.Queue;
import io.cloudevents.CloudEvent;
import io.jenkins.plugins.cdevents.sinks.HttpSink;
import io.jenkins.plugins.cdevents.sinks.KinesisSink;
import io.jenkins.plugins.cdevents.sinks.SyslogSink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import java.net.SocketTimeoutException;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class EventHandlerTest {

    @Test
    void sendsQueuedEventToConfiguredSink() throws Exception {
        try (MockedStatic<BuildCDEvent> mockBuildCDEvent = mockStatic(BuildCDEvent.class);
             MockedStatic<CDEventsGlobalConfig> mockCDEventsGlobalConfig = mockStatic(CDEventsGlobalConfig.class,
                     Answers.RETURNS_DEEP_STUBS);
             MockedConstruction<SyslogSink> sinks = mockConstruction(SyslogSink.class)) {
            CloudEvent mockCloudEvent = mock(CloudEvent.class);
            Queue.WaitingItem mockItem = mock(Queue.WaitingItem.class);
            mockBuildCDEvent.when(() -> BuildCDEvent.buildPipelineRunQueuedModel(any())).thenReturn(mockCloudEvent);
            mockCDEventsGlobalConfig.when(() -> CDEventsGlobalConfig.get().getSinkType()).thenReturn("syslog");

            EventHandler.captureEvent(EventState.QUEUED, mockItem, "enterWaiting");
            verify(sinks.constructed().get(0)).sendCloudEvent(mockCloudEvent);
        }
    }

    @Test
    void propagatesSinkTimeoutToTheDeliveryWorker() {
        SocketTimeoutException timeout = new SocketTimeoutException();
        CloudEvent event = mock(CloudEvent.class);
        Queue.WaitingItem item = mock(Queue.WaitingItem.class);
        try (MockedStatic<BuildCDEvent> builder = mockStatic(BuildCDEvent.class);
             MockedStatic<CDEventsGlobalConfig> config = mockStatic(CDEventsGlobalConfig.class, Answers.RETURNS_DEEP_STUBS);
             MockedConstruction<HttpSink> sinks = mockConstruction(HttpSink.class, (sink, context) ->
                     doThrow(timeout).when(sink).sendCloudEvent(event))) {
            builder.when(() -> BuildCDEvent.buildPipelineRunQueuedModel(item)).thenReturn(event);
            config.when(() -> CDEventsGlobalConfig.get().getSinkType()).thenReturn("http");

            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> EventHandler.captureEvent(EventState.QUEUED, item, "enterWaiting"));
            assertSame(timeout, failure.getCause());
        }
    }

    @Test
    void missingOptionalSdkIsReportedAsDeliveryFailure() throws Exception {
        CloudEvent event = mock(CloudEvent.class);
        Queue.WaitingItem item = mock(Queue.WaitingItem.class);
        NoClassDefFoundError missing = new NoClassDefFoundError("AmazonKinesis");
        try (MockedStatic<BuildCDEvent> builder = mockStatic(BuildCDEvent.class);
             MockedStatic<CDEventsGlobalConfig> config = mockStatic(CDEventsGlobalConfig.class, Answers.RETURNS_DEEP_STUBS);
             MockedConstruction<KinesisSink> sinks = mockConstruction(KinesisSink.class, (sink, context) ->
                     doThrow(missing).when(sink).sendCloudEvent(event))) {
            builder.when(() -> BuildCDEvent.buildPipelineRunQueuedModel(item)).thenReturn(event);
            config.when(() -> CDEventsGlobalConfig.get().getSinkType()).thenReturn("kinesis");

            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> EventHandler.captureEvent(EventState.QUEUED, item, "enterWaiting"));
            assertSame(missing, failure.getCause());
        }
    }
}
