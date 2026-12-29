/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents.listeners;

import hudson.model.FreeStyleBuild;
import hudson.model.Queue;
import hudson.model.TaskListener;
import io.jenkins.plugins.cdevents.CDEventsPlugin;
import io.jenkins.plugins.cdevents.EventState;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FutureRunnerTest {
    private static Throwable failure(CompletableFuture<Void> result) {
        return assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS)).getCause();
    }

    @Test
    void stepFloodDoesNotBlockBuildLifecycleOrRunOnListener() throws Exception {
        CountDownLatch busy = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        Thread submitting = Thread.currentThread();
        AtomicBoolean inline = new AtomicBoolean();
        FlowNode step = mock(FlowNode.class);
        IllegalStateException stop = new IllegalStateException("end of test");
        when(step.getExecution()).thenAnswer(invocation -> {
            if (Thread.currentThread() == submitting) {
                inline.set(true);
            } else {
                busy.countDown();
                assertTrue(release.await(15, TimeUnit.SECONDS));
            }
            throw stop;
        });
        FreeStyleBuild run = mock(FreeStyleBuild.class);
        AtomicReference<Thread> runThread = new AtomicReference<>();
        when(run.getParent()).thenAnswer(invocation -> {
            runThread.set(Thread.currentThread());
            throw stop;
        });
        Queue.WaitingItem item = mock(Queue.WaitingItem.class);
        List<CompletableFuture<Void>> workers = new ArrayList<>();
        List<CompletableFuture<Void>> queued = new ArrayList<>();
        long before = FutureRunner.statistics().get("events").get("rejected");
        try {
            for (int i = 0; i < 3; i++) {
                workers.add(FutureRunner.captureEvent(step));
            }
            assertTrue(busy.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 192; i++) {
                queued.add(FutureRunner.captureEvent(step));
            }
            assertTrue(queued.stream().noneMatch(CompletableFuture::isDone));
            assertInstanceOf(RejectedExecutionException.class, failure(FutureRunner.captureEvent(step)));
            assertInstanceOf(RejectedExecutionException.class,
                    failure(FutureRunner.captureEvent(EventState.QUEUED, item, "enterWaiting")));
            Map<String, Long> stats = FutureRunner.statistics().get("events");
            assertEquals(3L, stats.get("active"));
            assertEquals(192L, stats.get("queued"));
            assertEquals(before + 2, stats.get("rejected"));
            assertFalse(inline.get());
            verifyNoInteractions(item);

            for (EventState state : List.of(EventState.STARTED, EventState.FINISHED)) {
                assertSame(stop, failure(FutureRunner.captureEvent(state, run, TaskListener.NULL, "pipelineRun")));
                assertNotSame(submitting, runThread.get());
                assertTrue(runThread.get().getName().startsWith("cdevents-runs-"));
            }
        } finally {
            queued.forEach(future -> future.cancel(false));
            release.countDown();
        }
        for (CompletableFuture<Void> worker : workers) {
            assertSame(stop, failure(worker));
        }
    }

    @Test
    void aFailedDeliveryDoesNotDisableTheWorker() throws Exception {
        try (DeliveryQueue queue = new DeliveryQueue("test", 1, 1)) {
            IOException cause = new IOException("unreachable");
            assertSame(cause, failure(queue.submit(() -> {
                throw cause;
            })));
            CompletableFuture<Void> next = queue.submit(() -> assertTrue(Thread.currentThread().isDaemon()));
            next.get(5, TimeUnit.SECONDS);
            assertEquals(1L, queue.statistics().get("failed"));
            assertEquals(0L, queue.statistics().get("queued"));
        }
    }

    @Test
    void pluginStopShutsDownBothQueues() {
        try (MockedStatic<FutureRunner> runner = mockStatic(FutureRunner.class)) {
            new CDEventsPlugin().stop();
            runner.verify(FutureRunner::shutdown);
        }
    }

    @Test
    void shutdownInterruptsWorkerCancelsBacklogAndRejectsNewSubmissions() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        DeliveryQueue queue = new DeliveryQueue("test", 1, 1);
        CompletableFuture<Void> worker;
        CompletableFuture<Void> pending;
        try {
            worker = queue.submit(() -> {
                running.countDown();
                new CountDownLatch(1).await(15, TimeUnit.SECONDS);
            });
            assertTrue(running.await(5, TimeUnit.SECONDS));
            pending = queue.submit(() -> fail("queued work must be discarded on shutdown"));
        } finally {
            queue.close();
        }
        assertInstanceOf(InterruptedException.class, failure(worker));
        assertTrue(pending.isCancelled());
        assertInstanceOf(RejectedExecutionException.class,
                failure(queue.submit(() -> fail("stopped queue accepted work"))));
        assertEquals(0L, queue.statistics().get("queued"));
        assertEquals(1L, queue.statistics().get("rejected"));
    }
}
