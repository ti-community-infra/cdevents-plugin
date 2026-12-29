/**
 * Copyright FMR LLC <opensource@fidelity.com>
 * SPDX-License-Identifier: Apache-2.0
 */

package io.jenkins.plugins.cdevents;

import dev.cdevents.CDEvents;
import dev.cdevents.constants.CDEventConstants;
import dev.cdevents.events.*;
import dev.cdevents.exception.CDEventsException;
import dev.cdevents.models.CDEvent;
import hudson.model.Queue;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import io.cloudevents.CloudEvent;
import io.cloudevents.core.v03.CloudEventBuilder;
import io.jenkins.plugins.cdevents.models.JobModel;
import io.jenkins.plugins.cdevents.models.QueuedJobModel;
import io.jenkins.plugins.cdevents.models.StageModel;
import io.jenkins.plugins.cdevents.util.BoundedJson;
import io.jenkins.plugins.cdevents.util.EventLimits;
import io.jenkins.plugins.cdevents.util.ModelBuilder;
import io.jenkins.plugins.cdevents.util.OutcomeMapper;
import io.jenkins.plugins.cdevents.util.StepLogCapture;
import org.jenkinsci.plugins.workflow.actions.ErrorAction;
import org.jenkinsci.plugins.workflow.graph.FlowNode;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

public class BuildCDEvent {

    private static final Logger LOGGER = Logger.getLogger("BuildCDEvent");

    // SDK 0.1.2 logs the entire JSON payload at INFO in cdEventAsCloudEvent.
    // Keep its validation and v0.3 envelope without logging step output.
    private static CloudEvent toCloudEvent(CDEvent event) {
        byte[] data = BoundedJson.data(event);
        if (!CDEvents.validateCDEvent(event)) {
            throw new CDEventsException("CDEvent validation failed against schema URL - " + event.schemaURL());
        }
        return new CloudEventBuilder()
                .withId(UUID.randomUUID().toString())
                .withSource(event.getContext().getSource())
                .withType(event.getContext().getType())
                .withDataContentType("application/json")
                .withData(data)
                .withTime(OffsetDateTime.now())
                .build();
    }

    public static CloudEvent buildPipelineRunStartedModel(Run run,
                                                          TaskListener listener) throws IOException,
            InterruptedException {
        String pipelineFullName = EventLimits.field(run.getParent().getFullDisplayName());
        JobModel pipelineData = ModelBuilder.buildJobModel(run.getParent(), run, listener);
        LOGGER.log(Level.INFO, "Building PipelineRunStarted model for " + pipelineFullName);

        PipelineRunStartedCDEvent event = new PipelineRunStartedCDEvent();
        event.setSubjectId(EventLimits.field(run.getId()));
        event.setSource(EventLimits.source(run.getUrl()));
        event.setSubjectPipelineName(pipelineFullName);
        event.setSubjectUrl(EventLimits.source(run.getUrl()));
        event.setCustomData(pipelineData);
        event.setCustomDataContentType("application/json");

        return toCloudEvent(event);
    }

    public static CloudEvent buildPipelineRunFinishedModel(Run run,
                                                           TaskListener listener) throws IOException,
            InterruptedException {
        String pipelineFullName = EventLimits.field(run.getParent().getFullDisplayName());
        JobModel pipelineData = ModelBuilder.buildJobModel(run.getParent(), run, listener);
        LOGGER.log(Level.INFO, "Building PipelineRunFinished model for " + pipelineFullName);

        String errors;
        CDEventConstants.Outcome outcome;
        Result runResult = run.getResult();
        if (runResult != null) {
            outcome = OutcomeMapper.mapResultToOutcome(runResult);
            errors = outcome == CDEventConstants.Outcome.SUCCESS ? "" : run.getBuildStatusSummary().toString();
        } else {
            outcome = CDEventConstants.Outcome.ERROR;
            errors = "Run was not able to produce a result.";
        }

        PipelineRunFinishedCDEvent event = new PipelineRunFinishedCDEvent();

        event.setSubjectId(EventLimits.field(run.getId()));
        event.setSource(EventLimits.source(run.getUrl()));
        event.setSubjectPipelineName(pipelineFullName);
        event.setCustomData(pipelineData);
        event.setCustomDataContentType("application/json");
        event.setSubjectOutcome(outcome);
        event.setSubjectErrors(EventLimits.error(errors));

        return toCloudEvent(event);
    }

    public static CloudEvent buildPipelineRunQueuedModel(Queue.WaitingItem item) {
        String pipelineFullName = EventLimits.field(item.task.getFullDisplayName());
        QueuedJobModel pipelineData = ModelBuilder.buildQueuedJobModel(item);
        LOGGER.log(Level.INFO, "Building PipelineRunQueued model for " + pipelineFullName);

        PipelineRunQueuedCDEvent event = new PipelineRunQueuedCDEvent();
        event.setSubjectId(String.valueOf(item.getId()));
        event.setSource(EventLimits.source(item.task.getUrl()));
        event.setSubjectPipelineName(pipelineFullName);
        event.setCustomData(pipelineData);
        event.setCustomDataContentType("application/json");

        return toCloudEvent(event);
    }

    public static CloudEvent buildTaskRunStartedModel(Run run, FlowNode node) {
        String displayName = EventLimits.field(run.getParent().getFullDisplayName());
        StageModel taskRunData = ModelBuilder.buildTaskModel(run, node);
        LOGGER.info("Building TaskRunStarted model for " + displayName);

        TaskRunStartedCDEvent event = new TaskRunStartedCDEvent();

        event.setSource(EventLimits.source(run.getUrl()));
        event.setSubjectId(EventLimits.field(run.getId()));
        event.setSubjectTaskName(displayName);
        event.setSubjectPipelineRunId(EventLimits.field(run.getId()));
        event.setSubjectPipelineRunSource(EventLimits.source(run.getUrl()));
        event.setCustomData(taskRunData);
        event.setCustomDataContentType("application/json");

        return toCloudEvent(event);
    }

    public static CloudEvent buildTaskRunFinishedModel(Run run, FlowNode node) {
        try (StepLogCapture logs = StepLogCapture.tryOpen()) {
            return buildTaskRunFinishedModel(run, node, logs);
        }
    }

    static CloudEvent buildTaskRunFinishedModel(Run run, FlowNode node, StepLogCapture logs) {
        String displayName = EventLimits.field(run.getParent().getFullDisplayName());
        StageModel taskRunData = ModelBuilder.buildTaskModel(node, logs);

        String errors;
        CDEventConstants.Outcome outcome;
        ErrorAction nodeError = node.getError();
        if (nodeError != null) {
            outcome = OutcomeMapper.mapResultToOutcome(nodeError);
            errors = outcome == CDEventConstants.Outcome.SUCCESS ? "" : nodeError.getDisplayName();
        } else {
            outcome = CDEventConstants.Outcome.ERROR;
            errors = "Unable to get Display Name of the Node Error.";
        }

        LOGGER.info("Building TaskRunFinished model for " + displayName);

        TaskRunFinishedCDEvent event = new TaskRunFinishedCDEvent();
        event.setSource(EventLimits.source(run.getUrl()));
        event.setSubjectId(EventLimits.field(run.getId()));
        event.setSubjectTaskName(displayName);
        event.setSubjectPipelineRunId(EventLimits.field(run.getId()));
        event.setSubjectPipelineRunSource(EventLimits.source(run.getUrl()));
        event.setCustomData(taskRunData);
        event.setCustomDataContentType("application/json");

        event.setSubjectOutcome(outcome);
        event.setSubjectErrors(EventLimits.error(errors));

        return toCloudEvent(event);
    }
}
