/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents.listeners;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Bounded, best-effort delivery. Jenkins callbacks must never wait for a sink. */
final class DeliveryQueue implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(DeliveryQueue.class.getName());

    private static final long MAX_WAIT_NANOS = TimeUnit.SECONDS.toNanos(60);

    @FunctionalInterface
    interface Delivery<T> {
        void send(T source) throws Exception;
    }

    private final String name;
    private final ThreadPoolExecutor executor;
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong expired = new AtomicLong();
    private final AtomicLong collected = new AtomicLong();
    private final LongSupplier nanoTime;

    DeliveryQueue(String name, int workers, int capacity) {
        this(name, workers, capacity, System::nanoTime);
    }

    DeliveryQueue(String name, int workers, int capacity, LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
        this.name = name;
        AtomicLong sequence = new AtomicLong();
        executor = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity), runnable -> {
                    // Do not inherit request-specific thread locals or the submitting job's class loader.
                    Thread worker = new Thread(null, runnable, "cdevents-" + name + "-" + sequence.incrementAndGet(),
                            0, false);
                    worker.setDaemon(true);
                    worker.setContextClassLoader(DeliveryQueue.class.getClassLoader());
                    return worker;
                }, (task, pool) -> ((Task<?>) task).reject());
    }

    // Only promote the weak reference on a worker. The delivery callback must
    // take its source as an argument and never capture it in a closure.
    <T> CompletableFuture<Void> submit(WeakReference<T> source, Delivery<T> delivery) {
        if (executor.getQueue().remainingCapacity() == 0 && !executor.isShutdown()) {
            // Avoid copying the whole backlog on every rejected submission.
            // Complete futures outside the queue lock and only if removal wins
            // the race with dequeue or shutdown.
            long now = nanoTime.getAsLong();
            List<Task<?>> stale = new ArrayList<>();
            executor.getQueue().forEach(pending -> {
                Task<?> candidate = (Task<?>) pending;
                if (candidate.isStale(now)) {
                    stale.add(candidate);
                }
            });
            for (Task<?> candidate : stale) {
                if (executor.remove(candidate)) {
                    candidate.discard(now);
                }
            }
        }
        Task<T> task = new Task<>(source, delivery);
        executor.execute(task);
        return task.result;
    }

    Map<String, Long> statistics() {
        return Map.of("active", (long) executor.getActiveCount(), "queued", (long) executor.getQueue().size(),
                "rejected", rejected.get(), "failed", failed.get(), "expired", expired.get(), "collected", collected.get());
    }

    private void report(AtomicLong counter, String reason) {
        // Report the first occurrence and powers of two, without serializing the event or its exception.
        long total = counter.incrementAndGet();
        if ((total & (total - 1)) == 0) {
            LOGGER.log(Level.WARNING, "CDEvents {0} delivery {1} {2}", new Object[]{name, reason, statistics()});
        }
    }

    @Override
    public void close() {
        for (Runnable pending : executor.shutdownNow()) {
            ((Task<?>) pending).result.cancel(false);
        }
    }

    private final class Task<T> implements Runnable {
        private final long submitted = nanoTime.getAsLong();
        private final WeakReference<T> source;
        private final Delivery<T> delivery;
        private final CompletableFuture<Void> result = new CompletableFuture<>();

        Task(WeakReference<T> source, Delivery<T> delivery) {
            this.source = source;
            this.delivery = delivery;
        }

        boolean isStale(long now) {
            return result.isCancelled() || now - submitted >= MAX_WAIT_NANOS || source.get() == null;
        }

        void discard(long now) {
            if (result.isCancelled()) {
                return;
            }
            if (now - submitted >= MAX_WAIT_NANOS) {
                drop(expired, "expired");
            } else {
                drop(collected, "source collected");
            }
        }

        void reject() {
            drop(rejected, "queue full or stopped");
        }

        private void drop(AtomicLong counter, String reason) {
            result.completeExceptionally(new RejectedExecutionException("CDEvents " + name + " " + reason));
            report(counter, reason);
        }

        @Override
        public void run() {
            if (result.isCancelled()) {
                return;
            }
            if (nanoTime.getAsLong() - submitted >= MAX_WAIT_NANOS) {
                drop(expired, "expired");
                return;
            }
            T input = source.get();
            if (input == null) {
                drop(collected, "source collected");
                return;
            }
            try {
                delivery.send(input);
                result.complete(null);
            } catch (Throwable error) {
                if (error instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                result.completeExceptionally(error);
                Throwable cause = error.getCause() == null ? error : error.getCause();
                report(failed, "failed with " + cause.getClass().getSimpleName());
                if (error instanceof Error) {
                    throw (Error) error;
                }
            }
        }
    }
}
