/*
 * The MIT License
 *
 * Copyright 2026 CloudBees, Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package org.jenkinsci.plugins.workflow.steps.durable_task;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTrue;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.EnvVars;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.Result;
import hudson.model.TaskListener;
import java.io.IOException;
import java.io.OutputStream;
import java.io.Serial;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jenkinsci.plugins.durabletask.Controller;
import org.jenkinsci.plugins.durabletask.DurableTask;
import org.jenkinsci.plugins.durabletask.Handler;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.support.steps.ExecutorStepExecution;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.InboundAgentExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.DataBoundConstructor;

@WithJenkins
class RemovedNodeTimeoutResetTest {

    @RegisterExtension
    private static final BuildWatcherExtension buildWatcher = new BuildWatcherExtension();

    @RegisterExtension
    private final InboundAgentExtension inboundAgents = new InboundAgentExtension();

    private static volatile CountDownLatch initialCheckSucceeded;
    private static final AtomicBoolean failRemoteChecks = new AtomicBoolean();
    private static final AtomicInteger failedChecksAfterReconnect = new AtomicInteger();

    private JenkinsRule j;
    private boolean originalUseWatching;
    private long originalWatchingRecurrencePeriod;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        originalUseWatching = DurableTaskStep.USE_WATCHING;
        originalWatchingRecurrencePeriod = DurableTaskStep.WATCHING_RECURRENCE_PERIOD;
        initialCheckSucceeded = new CountDownLatch(1);
        failRemoteChecks.set(false);
        failedChecksAfterReconnect.set(0);
    }

    @AfterEach
    void tearDown() {
        DurableTaskStep.USE_WATCHING = originalUseWatching;
        DurableTaskStep.WATCHING_RECURRENCE_PERIOD = originalWatchingRecurrencePeriod;
        failRemoteChecks.set(false);
        failedChecksAfterReconnect.set(0);
    }

    @Issue("https://github.com/jenkinsci/workflow-durable-task-step-plugin/issues/609")
    @ParameterizedTest(name = "watching={0}")
    @ValueSource(booleans = {false, true})
    void timeoutDoesNotResetWhenRemoteCheckFailsAfterReconnect(boolean useWatching) throws Throwable {
        DurableTaskStep.USE_WATCHING = useWatching;
        if (useWatching) {
            DurableTaskStep.WATCHING_RECURRENCE_PERIOD = Duration.ofSeconds(2).toMillis();
        }

        inboundAgents.createAgent(j, "remote");

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("node('remote') { writeFile file: 'init.txt', text: 'init'; failAfterReconnect() }", true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();

        try {
            assertTrue(initialCheckSucceeded.await(30, TimeUnit.SECONDS), "initial remote check should succeed");
            assertTrue(b.isBuilding());

            inboundAgents.stop(j, "remote");
            j.waitForMessage("will wait for", b);

            failRemoteChecks.set(true);
            inboundAgents.start(j, "remote");

            await("remote check should fail repeatedly after reconnect")
                    .atMost(Duration.ofSeconds(20))
                    .until(() -> failedChecksAfterReconnect.get() >= 2);

            await("build should abort after TIMEOUT_WAITING_FOR_NODE_MILLIS instead of resetting timeout indefinitely")
                    .atMost(Duration.ofSeconds(45))
                    .until(() -> !b.isBuilding());
            j.assertBuildStatus(Result.ABORTED, b);
            j.assertLogContains(new ExecutorStepExecution.RemovedNodeTimeoutCause().getShortDescription(), b);
        } finally {
            if (b.isBuilding()) {
                failRemoteChecks.set(false);
                b.doTerm();
                j.waitForCompletion(b);
            }
        }
    }

    public static final class FailingCheckStep extends DurableTaskStep {

        @DataBoundConstructor
        public FailingCheckStep() {}

        @Override
        protected DurableTask task() {
            return new FailingCheckTask();
        }

        @TestExtension
        public static final class DescriptorImpl extends DurableTaskStepDescriptor {

            @Override
            public String getFunctionName() {
                return "failAfterReconnect";
            }

            @NonNull
            @Override
            public String getDisplayName() {
                return "Fail After Reconnect";
            }

        }

    }

    private static final class FailingCheckTask extends DurableTask {

        @Override
        public Controller launch(EnvVars env, FilePath workspace, Launcher launcher, TaskListener listener) {
            return new FailingCheckController();
        }

    }

    private static final class FailingCheckController extends Controller {

        @Serial
        private static final long serialVersionUID = 1L;

        @Override
        public boolean writeLog(FilePath workspace, OutputStream sink) {
            return false;
        }

        @Override
        public Integer exitStatus(FilePath workspace, Launcher launcher, TaskListener listener) {
            if (failRemoteChecks.get()) {
                failedChecksAfterReconnect.incrementAndGet();
                throw new IllegalStateException("Can't send a remote FilePath to a different remote channel");
            }
            initialCheckSucceeded.countDown();
            return null;
        }

        @Override
        public byte[] getOutput(FilePath workspace, Launcher launcher) {
            return new byte[0];
        }

        @Override
        public void stop(FilePath workspace, Launcher launcher) {}

        @Override
        public void cleanup(FilePath workspace) {}

        @Override
        public void watch(FilePath workspace, Handler handler, TaskListener listener) throws IOException, InterruptedException {
            // Accept watch mode without scheduling an agent-side watcher so check() drives exitStatus().
        }

    }

}
