/**
 * Copyright FMR LLC <opensource@fidelity.com>
 * SPDX-License-Identifier: Apache-2.0
 */

package io.jenkins.plugins.cdevents.util;

import hudson.model.*;
import io.jenkins.plugins.cdevents.models.*;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.actions.ArgumentsAction;
import org.jenkinsci.plugins.workflow.actions.LogAction;
import org.jenkinsci.plugins.workflow.cps.nodes.StepEndNode;
import org.jenkinsci.plugins.workflow.graph.FlowNode;

import java.io.IOException;
import java.util.List;
import java.util.Map;

public class ModelBuilder {
    private static final int MAX_PARENT_LOOKUPS = 8;

    public static JobModel buildJobModel(Job parent, Run run, TaskListener listener) throws IOException, InterruptedException {
        return buildJobModel(parent, run, run.getResult(), run.getDuration());
    }

    public static JobModel buildStartedJobModel(Job parent, Run run) throws IOException {
        // Delivery can run after completion. Never read final state for a start event.
        return buildJobModel(parent, run, null, 0L);
    }

    private static JobModel buildJobModel(Job parent, Run run, Result result, long duration) throws IOException {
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

        BuildModel buildModel = new BuildModel();
        buildModel.setNumber(run.getNumber());
        buildModel.setQueueId(run.getQueueId());
        buildModel.setUrl(EventLimits.field(run.getUrl()));
        buildModel.setDuration(duration);
        ParametersAction parametersAction = run.getAction(ParametersAction.class);
        // WorkflowRun.getEnvironment resolves macros across the entire build, even
        // when we only want three SCM fields. Never expand a template on this path.
        ScmState scmState = new ScmState();
        if (parametersAction != null) {
            Map<String, String> params = EventLimits.parameters(parametersAction);
            buildModel.setParameters(params);
            scmState.setUrl(params.get("GIT_URL"));
            scmState.setBranch(params.get("GIT_BRANCH"));
            scmState.setCommit(params.get("GIT_COMMIT"));
        }
        buildModel.setScmState(scmState);
        if (result != null) {
            buildModel.setStatus(result.toString());
        }
        if (rootUrl != null) {
            buildModel.setFullUrl(EventLimits.field(rootUrl) + EventLimits.field(run.getUrl()));
        }

        jobModel.setBuild(buildModel);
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

        EventLimits.causes(item).forEach(jobModel::addCause);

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
            FlowNode parent = selectParent(node.getParents());
            if (parent != null) {
                ArgumentsAction argumentsAction = parent.getAction(ArgumentsAction.class);
                if (argumentsAction != null) {
                    stageModel.setArguments(EventLimits.arguments(argumentsAction.getArguments()));
                }
                logs.capture(parent, stageModel);
            }
        }

        return stageModel;
    }

    // Keep the arguments and log together. A join may end with empty branches.
    // Inspect only a bounded suffix and open at most one log snapshot.
    private static FlowNode selectParent(List<FlowNode> parents) {
        int count = parents.size();
        if (count == 1) {
            return parents.get(0);
        }
        FlowNode fallback = null;
        int start = Math.max(0, count - MAX_PARENT_LOOKUPS);
        for (int i = count - 1; i >= start; i--) {
            FlowNode parent = parents.get(i);
            if (parent == null) {
                continue;
            }
            if (parent.getAction(LogAction.class) != null) {
                return parent;
            }
            if (fallback == null && parent.getAction(ArgumentsAction.class) != null) {
                fallback = parent;
            }
        }
        return fallback;
    }
}
