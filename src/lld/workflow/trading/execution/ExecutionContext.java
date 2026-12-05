package lld.workflow.trading.execution;

import lld.workflow.trading.model.ExecutionReport;

import java.util.Objects;

/** State shared by the steps of the execution workflow while processing one ACK or FILL. */
public final class ExecutionContext {

    private final ExecutionReport report;
    private final long receivedTime;

    public ExecutionContext(ExecutionReport report, long receivedTime) {
        this.report = Objects.requireNonNull(report, "report");
        this.receivedTime = receivedTime;
    }

    public ExecutionReport report() {
        return report;
    }

    public long receivedTime() {
        return receivedTime;
    }
}
