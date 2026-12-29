/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents.listeners;

import hudson.model.FreeStyleBuild;
import hudson.model.Queue;
import hudson.model.TaskListener;
import io.jenkins.plugins.cdevents.CDEventsPlugin;
import io.jenkins.plugins.cdevents.EventState;
import io.jenkins.plugins.cdevents.sinks.HttpSink;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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
    void dropsCollectedAndExpiredSourcesBeforeDeliveryAndRecovers() throws Exception {
        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicLong clock = new AtomicLong();
        try (DeliveryQueue queue = new DeliveryQueue("test", 1, 3, clock::get)) {
            WeakReference<Object> live = new WeakReference<>(queue);
            CompletableFuture<Void> worker = queue.submit(live, ignored -> {
                busy.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
            });
            assertTrue(busy.await(5, TimeUnit.SECONDS));
            CompletableFuture<Void> old = queue.submit(live, ignored -> fail("stale delivery"));
            clock.set(TimeUnit.SECONDS.toNanos(60));
            WeakReference<Object> gone = new WeakReference<>(queue);
            CompletableFuture<Void> lost = queue.submit(gone, ignored -> fail("collected delivery"));
            gone.clear();
            CompletableFuture<Void> fresh = queue.submit(live, value -> assertSame(queue, value));
            release.countDown();
            worker.get(5, TimeUnit.SECONDS);
            assertInstanceOf(RejectedExecutionException.class, failure(old));
            assertInstanceOf(RejectedExecutionException.class, failure(lost));
            fresh.get(5, TimeUnit.SECONDS);
            assertEquals(1L, queue.statistics().get("collected"));
            assertEquals(1L, queue.statistics().get("expired"));
            assertEquals(0L, queue.statistics().get("failed"));
        } finally {
            release.countDown();
        }
    }

    @Test
    void aFailedDeliveryDoesNotDisableTheWorker() throws Exception {
        try (DeliveryQueue queue = new DeliveryQueue("test", 1, 1)) {
            IOException cause = new IOException("unreachable");
            assertSame(cause, failure(queue.submit(new WeakReference<>(queue), ignored -> {
                throw cause;
            })));
            CompletableFuture<Void> next = queue.submit(new WeakReference<>(queue), ignored -> assertTrue(Thread.currentThread().isDaemon()));
            next.get(5, TimeUnit.SECONDS);
            assertEquals(1L, queue.statistics().get("failed"));
            assertEquals(0L, queue.statistics().get("queued"));
        }
    }

    @Test
    void pluginStopShutsDownBothQueues() {
        try (MockedStatic<FutureRunner> runner = mockStatic(FutureRunner.class);
             MockedStatic<HttpSink> http = mockStatic(HttpSink.class)) {
            new CDEventsPlugin().stop();
            runner.verify(FutureRunner::shutdown);
            http.verify(HttpSink::shutdown);
        }
    }

    @Test
    void shutdownInterruptsWorkerCancelsBacklogAndRejectsNewSubmissions() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        DeliveryQueue queue = new DeliveryQueue("test", 1, 1);
        CompletableFuture<Void> worker;
        CompletableFuture<Void> pending;
        try {
            worker = queue.submit(new WeakReference<>(queue), ignored -> {
                running.countDown();
                new CountDownLatch(1).await(15, TimeUnit.SECONDS);
            });
            assertTrue(running.await(5, TimeUnit.SECONDS));
            pending = queue.submit(new WeakReference<>(queue), ignored -> fail("queued work must be discarded on shutdown"));
        } finally {
            queue.close();
        }
        assertInstanceOf(InterruptedException.class, failure(worker));
        assertTrue(pending.isCancelled());
        assertInstanceOf(RejectedExecutionException.class,
                failure(queue.submit(new WeakReference<>(queue), ignored -> fail("stopped queue accepted work"))));
        assertEquals(0L, queue.statistics().get("queued"));
        assertEquals(1L, queue.statistics().get("rejected"));
    }

    @Test
    void reclaimsStaleCollectedAndCancelledSlotsBeforeRejectingFreshWork() throws Exception {
        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicLong clock = new AtomicLong();
        try (DeliveryQueue queue = new DeliveryQueue("runs", 1, 4, clock::get)) {
            WeakReference<Object> live = new WeakReference<>(queue);
            List<String> sent = new ArrayList<>();
            queue.submit(live, ignored -> {
                busy.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
            });
            assertTrue(busy.await(5, TimeUnit.SECONDS));
            var old = queue.submit(live, ignored -> fail("expired"));
            clock.set(TimeUnit.SECONDS.toNanos(61));
            var first = queue.submit(live, ignored -> sent.add("first"));
            WeakReference<Object> gone = new WeakReference<>(queue);
            var lost = queue.submit(gone, ignored -> fail("collected"));
            gone.clear();
            var cancelled = queue.submit(live, ignored -> fail("cancelled"));
            cancelled.cancel(false);
            var fresh = queue.submit(live, ignored -> sent.add("fresh"));
            assertFalse(fresh.isDone());
            assertEquals(2L, queue.statistics().get("queued"));
            assertEquals(0L, queue.statistics().get("rejected"));
            assertEquals(1L, queue.statistics().get("expired"));
            assertEquals(1L, queue.statistics().get("collected"));
            assertInstanceOf(RejectedExecutionException.class, failure(old));
            assertInstanceOf(RejectedExecutionException.class, failure(lost));
            assertTrue(cancelled.isCancelled());
            release.countDown();
            first.get(5, TimeUnit.SECONDS);
            fresh.get(5, TimeUnit.SECONDS);
            assertEquals(List.of("first", "fresh"), sent);
        } finally {
            release.countDown();
        }
    }

    @Test
    void missingKinesisDependencyDoesNotReplaceTheWorker() throws Exception {
        try (DeliveryQueue queue = new DeliveryQueue("optional", 1, 4)) {
            var controller = mock(jenkins.model.Jenkins.class);
            var source = new WeakReference<>(controller);
            AtomicReference<Thread> worker = new AtomicReference<>();
            for (int i = 0; i < 3; i++) {
                Throwable failure = failure(queue.submit(source, instance -> {
                    worker.compareAndSet(null, Thread.currentThread());
                    assertSame(worker.get(), Thread.currentThread());
                    try (var jenkinsMock = mockStatic(jenkins.model.Jenkins.class)) {
                        jenkinsMock.when(jenkins.model.Jenkins::get).thenReturn(instance);
                        new io.jenkins.plugins.cdevents.sinks.KinesisSink();
                    }
                }));
                assertInstanceOf(IllegalStateException.class, failure);
            }
            queue.submit(source, instance -> assertSame(worker.get(), Thread.currentThread()))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(3L, queue.statistics().get("failed"));
            java.lang.ref.Reference.reachabilityFence(controller);
        }
    }
}
