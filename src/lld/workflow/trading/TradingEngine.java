package lld.workflow.trading;

import lld.workflow.trading.cancel.CancelContext;
import lld.workflow.trading.cancel.CancelLookupStep;
import lld.workflow.trading.cancel.CancelableCheckStep;
import lld.workflow.trading.cancel.MarkCancelPendingStep;
import lld.workflow.trading.cancel.RouteCancelStep;
import lld.workflow.trading.cancel.ValidateCancelStep;
import lld.workflow.trading.execution.ApplyExecutionStep;
import lld.workflow.trading.execution.DuplicateExecutionCheckStep;
import lld.workflow.trading.execution.ExecutionContext;
import lld.workflow.trading.execution.FillCheckStep;
import lld.workflow.trading.execution.OrderLookupStep;
import lld.workflow.trading.execution.PublishExecutionStep;
import lld.workflow.trading.execution.StateTransitionCheckStep;
import lld.workflow.trading.execution.ValidateExecutionReportStep;
import lld.workflow.trading.model.CancelRequest;
import lld.workflow.trading.model.Execution;
import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.model.FieldLimits;
import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.model.Order;
import lld.workflow.trading.model.OrderStatus;
import lld.workflow.trading.order.DuplicateOrderCheckStep;
import lld.workflow.trading.order.EnrichOrderStep;
import lld.workflow.trading.order.MarketRulesCheckStep;
import lld.workflow.trading.order.OrderContext;
import lld.workflow.trading.order.PersistOrderStep;
import lld.workflow.trading.order.RiskCheckStep;
import lld.workflow.trading.order.RouteOrderStep;
import lld.workflow.trading.order.ValidateOrderStep;
import lld.workflow.trading.refdata.SecurityMaster;
import lld.workflow.trading.store.OffHeapExecutionStore;
import lld.workflow.trading.store.OffHeapOrderStore;
import lld.workflow.trading.store.OffHeapStringIndex;
import lld.workflow.trading.store.OrderIdScheme;
import lld.workflow.trading.workflow.Workflow;
import lld.workflow.trading.workflow.WorkflowResult;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * One partition of the trading system: its off-heap stores and the three workflows that change them.
 *
 * <pre>
 * order:     Validate -> DuplicateOrderCheck -> Enrich -> MarketRulesCheck -> RiskCheck -> Persist -> Route
 * cancel:    Validate -> CancelLookup -> CancelableCheck -> MarkCancelPending -> RouteCancel
 * execution: Validate -> DuplicateExecutionCheck -> OrderLookup -> StateTransitionCheck -> FillCheck
 *            -> Apply -> Publish
 * </pre>
 *
 * <p><b>Single-threaded, no locks.</b> An engine must only ever be used by one thread at a time. In a
 * {@link TradingSystem}, each engine is used only by its partition's consumer thread, which is what lets
 * the stores and workflows run without any locking. It can also be used directly, e.g. in tests.
 *
 * <p><b>Rejected orders.</b> An order rejected before the Persist step is not stored and gets no
 * execution; the caller learns why from the {@link WorkflowResult}. An order that is stored but cannot
 * be routed is kept and marked {@link OrderStatus#REJECTED}, so its clOrdId cannot be reused. A cancel
 * that cannot be routed is undone: the order returns to its previous status.
 */
public final class TradingEngine {

    /** Step names of each workflow, in order (the same for every engine). */
    public static final List<String> ORDER_STEPS = List.of("ValidateOrderStep", "DuplicateOrderCheckStep",
            "EnrichOrderStep", "MarketRulesCheckStep", "RiskCheckStep", "PersistOrderStep", "RouteOrderStep");
    public static final List<String> CANCEL_STEPS = List.of("ValidateCancelStep", "CancelLookupStep",
            "CancelableCheckStep", "MarkCancelPendingStep", "RouteCancelStep");
    public static final List<String> EXECUTION_STEPS = List.of("ValidateExecutionReportStep",
            "DuplicateExecutionCheckStep", "OrderLookupStep", "StateTransitionCheckStep", "FillCheckStep",
            "ApplyExecutionStep", "PublishExecutionStep");

    private final Clock clock;
    private final OffHeapOrderStore orderStore;
    private final OffHeapExecutionStore executionStore;
    private final OffHeapStringIndex appliedExecIds;
    private final Workflow<OrderContext> orderWorkflow;
    private final Workflow<CancelContext> cancelWorkflow;
    private final Workflow<ExecutionContext> executionWorkflow;

    /** A standalone, single-partition engine. */
    public TradingEngine(TradingConfig config, SecurityMaster securityMaster, OutputFacade outputFacade, Clock clock) {
        this(config, OrderIdScheme.SINGLE, securityMaster, outputFacade, clock);
    }

    /** The engine of one partition; it assigns order ids from {@code ids}. */
    public TradingEngine(TradingConfig config, OrderIdScheme ids, SecurityMaster securityMaster,
                         OutputFacade outputFacade, Clock clock) {
        this(Objects.requireNonNull(config, "config"),
                new OffHeapOrderStore(config.orderCapacity(), Objects.requireNonNull(ids, "ids")),
                new OffHeapExecutionStore(config.orderCapacity(), ids),
                new OffHeapStringIndex(config.execIdCapacity(), FieldLimits.EXEC_ID),
                securityMaster, outputFacade, clock);
    }

    /**
     * Recreates an engine from a {@link #snapshot()}, e.g. on the node a partition is moving to. The new
     * engine sends through {@code outputFacade} and reads {@code clock}, which may differ from the original's.
     */
    public static TradingEngine restore(TradingConfig config, Snapshot snapshot, SecurityMaster securityMaster,
                                        OutputFacade outputFacade, Clock clock) {
        Objects.requireNonNull(config, "config");
        return new TradingEngine(config,
                OffHeapOrderStore.restore(config.orderCapacity(), snapshot.orders()),
                OffHeapExecutionStore.restore(config.orderCapacity(), snapshot.executions()),
                OffHeapStringIndex.restore(config.execIdCapacity(), FieldLimits.EXEC_ID, snapshot.appliedExecIds()),
                securityMaster, outputFacade, clock);
    }

    /** Full state of an engine, copied on-heap so it can be sent to another node. */
    public record Snapshot(OffHeapOrderStore.Snapshot orders, OffHeapExecutionStore.Snapshot executions,
                           OffHeapStringIndex.Snapshot appliedExecIds) {

        public Snapshot {
            Objects.requireNonNull(orders, "orders");
            Objects.requireNonNull(executions, "executions");
            Objects.requireNonNull(appliedExecIds, "appliedExecIds");
        }
    }

    private TradingEngine(TradingConfig config, OffHeapOrderStore orderStore, OffHeapExecutionStore executionStore,
                          OffHeapStringIndex appliedExecIds, SecurityMaster securityMaster, OutputFacade outputFacade,
                          Clock clock) {
        Objects.requireNonNull(securityMaster, "securityMaster");
        Objects.requireNonNull(outputFacade, "outputFacade");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.orderStore = orderStore;
        this.executionStore = executionStore;
        this.appliedExecIds = appliedExecIds;

        this.orderWorkflow = Workflow.<OrderContext>named("order")
                .step(new ValidateOrderStep())
                .step(new DuplicateOrderCheckStep(orderStore))
                .step(new EnrichOrderStep(securityMaster))
                .step(new MarketRulesCheckStep())
                .step(new RiskCheckStep(config.maxOrderQty(), config.maxOrderNotional()))
                .step(new PersistOrderStep(orderStore, executionStore))
                .step(new RouteOrderStep(orderStore, outputFacade))
                .build();

        this.cancelWorkflow = Workflow.<CancelContext>named("cancel")
                .step(new ValidateCancelStep())
                .step(new CancelLookupStep(orderStore))
                .step(new CancelableCheckStep(executionStore))
                .step(new MarkCancelPendingStep(executionStore))
                .step(new RouteCancelStep(orderStore, outputFacade))
                .build();

        this.executionWorkflow = Workflow.<ExecutionContext>named("execution")
                .step(new ValidateExecutionReportStep())
                .step(new DuplicateExecutionCheckStep(appliedExecIds))
                .step(new OrderLookupStep(executionStore))
                .step(new StateTransitionCheckStep(executionStore))
                .step(new FillCheckStep(orderStore, executionStore))
                .step(new ApplyExecutionStep(executionStore, appliedExecIds))
                .step(new PublishExecutionStep(executionStore, outputFacade))
                .build();
    }

    public WorkflowResult onNewOrder(NewOrderRequest request) {
        OrderContext context = new OrderContext(request, clock.millis());
        WorkflowResult result = orderWorkflow.run(context);
        // Stored but not routed: the exchange does not have it, so it can never trade.
        if (!result.isCompleted() && context.isPersisted()
                && executionStore.status(context.orderId()) == OrderStatus.PENDING_NEW) {
            executionStore.reject(context.orderId(), result.step() + ": " + result.reason(), clock.millis());
        }
        return result;
    }

    public WorkflowResult onCancelRequest(CancelRequest request) {
        CancelContext context = new CancelContext(request, clock.millis());
        WorkflowResult result = cancelWorkflow.run(context);
        // Marked PENDING_CANCEL but the cancel never reached the exchange: undo the mark.
        if (!result.isCompleted() && context.isMarkedPending() && executionStore.isCancelPending(context.orderId())) {
            executionStore.applyCancelRejected(context.orderId(),
                    "cancel not sent: " + result.step() + ": " + result.reason(), clock.millis());
        }
        return result;
    }

    public WorkflowResult onExecutionReport(ExecutionReport report) {
        return executionWorkflow.run(new ExecutionContext(report, clock.millis()));
    }

    public Optional<Order> order(long orderId) {
        return orderStore.read(orderId);
    }

    public Optional<Execution> execution(long orderId) {
        return executionStore.read(orderId);
    }

    /** Order id of a client order id, if that order is stored in this engine. */
    public OptionalLong orderIdOf(String clOrdId) {
        if (!FieldLimits.isValidText(clOrdId, FieldLimits.CL_ORD_ID)) {
            return OptionalLong.empty();
        }
        long orderId = orderStore.findOrderId(clOrdId);
        return orderId == OffHeapOrderStore.NOT_FOUND ? OptionalLong.empty() : OptionalLong.of(orderId);
    }

    public int orderCount() {
        return orderStore.size();
    }

    /** Step names of the order workflow, in order. */
    public List<String> orderWorkflowSteps() {
        return orderWorkflow.stepNames();
    }

    /** Step names of the cancel workflow, in order. */
    public List<String> cancelWorkflowSteps() {
        return cancelWorkflow.stepNames();
    }

    /** Step names of the execution workflow, in order. */
    public List<String> executionWorkflowSteps() {
        return executionWorkflow.stepNames();
    }

    /** Copies the engine's whole state (orders, executions, applied execIds) for transfer to another node. */
    public Snapshot snapshot() {
        return new Snapshot(orderStore.snapshot(), executionStore.snapshot(), appliedExecIds.snapshot());
    }

    /** Total off-heap bytes reserved by this engine's stores. */
    public long offHeapBytes() {
        return orderStore.offHeapBytes() + executionStore.offHeapBytes() + appliedExecIds.offHeapBytes();
    }
}
