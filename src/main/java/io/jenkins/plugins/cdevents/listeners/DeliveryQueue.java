/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents.listeners;

import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Bounded, best-effort delivery. Jenkins callbacks must never wait for a sink. */
final class DeliveryQueue implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(DeliveryQueue.class.getName());

    @FunctionalInterface
    interface Delivery {
        void send() throws Exception;
    }

    private final String name;
    private final ThreadPoolExecutor executor;
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    DeliveryQueue(String name, int workers, int capacity) {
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
                }, (task, pool) -> ((Task) task).reject());
    }

    CompletableFuture<Void> submit(Delivery delivery) {
        Task task = new Task(delivery);
        executor.execute(task);
        return task.result;
    }

    Map<String, Long> statistics() {
        return Map.of("active", (long) executor.getActiveCount(), "queued", (long) executor.getQueue().size(),
                "rejected", rejected.get(), "failed", failed.get());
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
            ((Task) pending).result.cancel(false);
        }
    }

    private final class Task implements Runnable {
        private final Delivery delivery;
        private final CompletableFuture<Void> result = new CompletableFuture<>();

        Task(Delivery delivery) {
            this.delivery = delivery;
        }

        void reject() {
            result.completeExceptionally(new RejectedExecutionException("CDEvents " + name + " queue full or stopped"));
            report(rejected, "rejected");
        }

        @Override
        public void run() {
            if (result.isCancelled()) {
                return;
            }
            try {
                delivery.send();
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
