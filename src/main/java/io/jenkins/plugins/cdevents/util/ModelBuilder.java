/**
 * Copyright FMR LLC <opensource@fidelity.com>
 * SPDX-License-Identifier: Apache-2.0
 */

package io.jenkins.plugins.cdevents.util;

import hudson.EnvVars;
import hudson.model.*;
import io.jenkins.plugins.cdevents.models.*;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.actions.ArgumentsAction;
import org.jenkinsci.plugins.workflow.cps.nodes.StepEndNode;
import org.jenkinsci.plugins.workflow.graph.FlowNode;

import java.io.IOException;

public class ModelBuilder {

    public static JobModel buildJobModel(Job parent, Run run, TaskListener listener) throws IOException, InterruptedException {

        String rootUrl = Jenkins.get().getRootUrl();

        JobModel jobModel = new JobModel();

        jobModel.setName(EventLimits.field(parent.getName()));
        jobModel.setDisplayName(EventLimits.field(parent.getDisplayName()));
        jobModel.setUrl(EventLimits.field(parent.getUrl()));

        String userName = Jenkins.getAuthentication2().getCredentials().toString();
        User user = Jenkins.get().getUser(userName);
        if (user != null) {
            jobModel.setUserId(EventLimits.field(user.getId()));
            jobModel.setUserName(EventLimits.field(user.getFullName()));
        }

        Result result = run.getResult();

        BuildModel buildModel = new BuildModel();
        buildModel.setNumber(run.getNumber());
        buildModel.setQueueId(run.getQueueId());
        buildModel.setUrl(EventLimits.field(run.getUrl()));
        buildModel.setDuration(run.getDuration());
        ParametersAction parametersAction = run.getAction(ParametersAction.class);
        if (parametersAction != null) {
            buildModel.setParameters(EventLimits.parameters(run, parametersAction));
        }
        jobModel.setBuild(buildModel);

        EnvVars envVars = run.getEnvironment(listener);

        ScmState scmState = new ScmState();
        if (envVars.get("GIT_URL") != null) {
            scmState.setUrl(EventLimits.field(envVars.get("GIT_URL")));
        }
        if (envVars.get("GIT_BRANCH") != null) {
            scmState.setBranch(EventLimits.field(envVars.get("GIT_BRANCH")));
        }
        if (envVars.get("GIT_COMMIT") != null) {
            scmState.setCommit(EventLimits.field(envVars.get("GIT_COMMIT")));
        }
        buildModel.setScmState(scmState);
        if (result != null) {
            buildModel.setStatus(result.toString());
        }
        if (rootUrl != null) {
            buildModel.setFullUrl(EventLimits.field(rootUrl) + EventLimits.field(run.getUrl()));
        }

        return jobModel;
    }

    public static QueuedJobModel buildQueuedJobModel(Queue.WaitingItem item) {
        String rootUrl = Jenkins.get().getRootUrl();

        QueuedJobModel jobModel = new QueuedJobModel();

        jobModel.setName(EventLimits.field(item.task.getFullDisplayName()));
        jobModel.setUrl(EventLimits.field(rootUrl) + EventLimits.field(item.task.getUrl()) + item.getId() + '/');
        jobModel.setId(item.getId());

        String userName = Jenkins.getAuthentication2().getCredentials().toString();
        User user = Jenkins.get().getUser(userName);
        if (user != null) {
            jobModel.setUserId(EventLimits.field(user.getId()));
            jobModel.setUserName(EventLimits.field(user.getFullName()));
        }

        item.getCauses().stream().limit(8)
                .forEach(cause -> jobModel.addCause(EventLimits.field(cause.getShortDescription())));

        return jobModel;
    }

    public static StageModel buildTaskModel(Run run, FlowNode node) {
        if (!(node instanceof StepEndNode)) {
            return taskMetadata(node);
        }
        try (StepLogCapture logs = StepLogCapture.tryOpen()) {
            return buildTaskModel(node, logs);
        }
    }

    private static StageModel taskMetadata(FlowNode node) {
        StageModel stageModel = new StageModel();

        stageModel.setStageName(EventLimits.field(node.getDisplayName()));
        try {
            stageModel.setStageNodeUrl(EventLimits.field(node.getUrl()));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        return stageModel;
    }

    public static StageModel buildTaskModel(FlowNode node, StepLogCapture logs) {
        StageModel stageModel = taskMetadata(node);
        if (node instanceof StepEndNode) {
            StepEndNode stepEndNode = (StepEndNode) node;
            stepEndNode.getParents().forEach(parent -> {
                ArgumentsAction argumentsAction = parent.getAction(ArgumentsAction.class);
                if (argumentsAction != null) {
                    stageModel.setArguments(EventLimits.arguments(argumentsAction.getArguments()));
                }

                logs.capture(parent, stageModel);
            });
        }

        return stageModel;
    }
}
