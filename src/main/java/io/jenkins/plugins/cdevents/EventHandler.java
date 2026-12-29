/**
 * Copyright FMR LLC <opensource@fidelity.com>
 * SPDX-License-Identifier: Apache-2.0
 */

package io.jenkins.plugins.cdevents;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.model.Queue;
import hudson.model.Run;
import hudson.model.TaskListener;
import io.cloudevents.CloudEvent;
import io.jenkins.plugins.cdevents.sinks.HttpSink;
import io.jenkins.plugins.cdevents.sinks.KinesisSink;
import io.jenkins.plugins.cdevents.sinks.SyslogSink;
import io.jenkins.plugins.cdevents.util.StepLogCapture;
import org.apache.commons.lang.NotImplementedException;
import org.jenkinsci.plugins.workflow.cps.nodes.StepStartNode;
import org.jenkinsci.plugins.workflow.graph.FlowNode;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

@SuppressFBWarnings(value = "DM_CONVERT_CASE",
        justification = "Platform default encoding is OK for these values")
public class EventHandler {

    private static final Logger LOGGER = Logger.getLogger("EventHandler");

    public static void captureEvent(EventState eventState, Run run, TaskListener listener, String eventType)
            throws IOException, InterruptedException {
        CloudEvent cdEvent = null;
        LOGGER.log(Level.INFO, "captureEvent of type " + eventType);
        switch (eventType) {
            case "pipelineRun":
                cdEvent = pipelineRunEvent(eventState, run, listener);
                break;
            case "taskRun": // TODO
                LOGGER.log(Level.WARNING, "capture event taskRun not yet implemented");
                break;
            default:
                LOGGER.log(Level.WARNING, "no capture event matched " + eventType);
                break;
        }
        sendEvent(cdEvent);
    }

    public static void captureEvent(EventState eventState, Queue.WaitingItem item, String eventType) {
        CloudEvent cdEvent = null;
        LOGGER.log(Level.INFO, "captureEvent of type " + eventType);
        if (eventType.equals("enterWaiting")) {
            cdEvent = pipelineRunEvent(eventState, item);
        } else {
            LOGGER.log(Level.WARNING, "no capture event matched " + eventType);
        }
        sendEvent(cdEvent);
    }

    private static CloudEvent pipelineRunEvent(EventState eventState, Queue.WaitingItem item) {
        CloudEvent pipelineRunEvent = null;
        LOGGER.log(Level.INFO, "pipelineRunEvent of type " + eventState.toString().toLowerCase());
        if (eventState.toString().equalsIgnoreCase("queued")) {
            pipelineRunEvent = BuildCDEvent.buildPipelineRunQueuedModel(item);
        } else {
            LOGGER.log(Level.WARNING, "No event action " + eventState + " was found for pipelineRun");
        }
        return pipelineRunEvent;
    }

    private static CloudEvent pipelineRunEvent(EventState eventState, Run run, TaskListener listener)
            throws IOException, InterruptedException {
        CloudEvent pipelineRunEvent = null;
        LOGGER.log(Level.INFO, "pipelineRunEvent of type " + eventState.toString().toLowerCase());
        switch (eventState.toString().toLowerCase()) {
            case "started":
                pipelineRunEvent = BuildCDEvent.buildPipelineRunStartedModel(run, listener);
                break;
            case "finished":
                pipelineRunEvent = BuildCDEvent.buildPipelineRunFinishedModel(run, listener);
                break;
            default:
                LOGGER.log(Level.WARNING, "No event action " + eventState + " was found for pipelineRun");
                break;
        }
        return pipelineRunEvent;
    }

    private static void sendEvent(CloudEvent cloudEvent) {
        String sinkType = CDEventsGlobalConfig.get().getSinkType();
        CDEventsSink sink = null;
        try {
            switch (sinkType) {
                case "kinesis":
                    try {
                        new KinesisSink().sendCloudEvent(cloudEvent);
                        return;
                    } catch (NoClassDefFoundError missingSdk) {
                        // The optional SDK may fail to link before the constructor can check it.
                        throw new IllegalStateException("Kinesis SDK unavailable", missingSdk);
                    }
                case "http":
                    sink = new HttpSink();
                    break;
                case "syslog":
                    sink = new SyslogSink();
                    break;
                default:
                    throw new NotImplementedException("The following sink type " + sinkType + " is not supported");
            }

            sink.sendCloudEvent(cloudEvent);

        } catch (IOException | ReflectiveOperationException error) {
            throw new IllegalStateException("Failed to send CDEvent to " + sinkType, error);
        }
    }

    public static void captureEvent(FlowNode node) {
        Queue.Executable exec;
        try {
            exec = node.getExecution().getOwner().getExecutable();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        if (!(exec instanceof Run)) {
            LOGGER.warning("Unable to get Run object from FlowNode " + node);
            return;
        }

        Run<?, ?> run = (Run<?, ?>) exec;
        if (node instanceof StepStartNode) {
            sendEvent(BuildCDEvent.buildTaskRunStartedModel(run, node));
        } else {
            try (StepLogCapture logs = StepLogCapture.tryOpen()) {
                sendEvent(BuildCDEvent.buildTaskRunFinishedModel(run, node, logs));
            }
        }
    }
}
