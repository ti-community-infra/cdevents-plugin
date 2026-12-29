/**
 * Copyright FMR LLC <opensource@fidelity.com>
 * SPDX-License-Identifier: Apache-2.0
 */

package io.jenkins.plugins.cdevents.listeners;

import hudson.model.Queue;
import hudson.model.Run;
import hudson.model.TaskListener;
import io.jenkins.plugins.cdevents.EventHandler;
import io.jenkins.plugins.cdevents.EventState;
import org.jenkinsci.plugins.workflow.graph.FlowNode;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public class FutureRunner {

    // A flood of step events must not consume the workers or queue reserved for build lifecycle events.
    private static final DeliveryQueue RUNS = new DeliveryQueue("runs", 1, 64);
    private static final DeliveryQueue EVENTS = new DeliveryQueue("events", 3, 192);

    public static CompletableFuture<Void> captureEvent(EventState eventState, Run run, TaskListener listener,
                                                       String eventType) {
        // The model no longer needs a build listener. Do not pin its output stream.
        return RUNS.submit(new WeakReference<>(run),
                source -> EventHandler.captureEvent(eventState, source, TaskListener.NULL, eventType));
    }

    public static CompletableFuture<Void> captureEvent(EventState eventState, Queue.WaitingItem item,
                                                       String eventType) {
        return EVENTS.submit(new WeakReference<>(item),
                source -> EventHandler.captureEvent(eventState, source, eventType));
    }

    public static CompletableFuture<Void> captureEvent(FlowNode node) {
        return EVENTS.submit(new WeakReference<>(node), EventHandler::captureEvent);
    }

    public static Map<String, Map<String, Long>> statistics() {
        return Map.of("runs", RUNS.statistics(), "events", EVENTS.statistics());
    }

    public static void shutdown() {
        EVENTS.close();
        RUNS.close();
    }
}
