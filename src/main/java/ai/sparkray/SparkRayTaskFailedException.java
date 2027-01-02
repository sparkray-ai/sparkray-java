package ai.sparkray;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.Optional;

/**
 * A task ended {@code failed}, {@code expired} or {@code canceled}.
 *
 * <p>Raised by {@link SparkRayClient#run}. {@link SparkRayClient#waitForTerminal(String)} returns
 * such a record instead, for callers that prefer to branch on {@link TaskRecord#state()}.
 * {@link #cost()} is the final charge only when {@link #settled()} is true; a failed task normally
 * releases its reservation in full.
 */
public final class SparkRayTaskFailedException extends SparkRayException {

    private static final long serialVersionUID = 1L;

    /**
     * @serial the task identifier
     */
    private final String taskId;
    private final transient TaskRecord task;

    SparkRayTaskFailedException(TaskRecord task) {
        super("task " + Objects.requireNonNull(task, "task").taskId() + " ended "
                + (task.state() == null ? "without a state" : task.state().wireValue())
                + (task.errorCode() == null ? "" : " (" + task.errorCode().wireValue() + ")")
                + (task.errorMessage() == null || task.errorMessage().isEmpty() ? "" : ": " + task.errorMessage()));
        this.taskId = task.taskId();
        this.task = task;
    }

    /**
     * Always {@link SparkRayErrorKind#TASK_FAILED}.
     *
     * @return {@link SparkRayErrorKind#TASK_FAILED}
     */
    @Override
    public SparkRayErrorKind kind() {
        return SparkRayErrorKind.TASK_FAILED;
    }

    /**
     * The task that failed.
     *
     * @return the task identifier; the one the task was accepted under when its record carried none
     */
    @Override
    public String taskId() {
        return taskId == null || taskId.isBlank() ? super.taskId() : taskId;
    }

    /**
     * The terminal record, when this exception was not deserialized.
     *
     * @return the terminal record, or empty after Java deserialization
     */
    public Optional<TaskRecord> task() {
        return Optional.ofNullable(task);
    }

    /**
     * The task's failure identifier.
     *
     * @return the error code, or empty when the record carried none
     */
    public Optional<TaskErrorCode> errorCode() {
        return task == null ? Optional.empty() : Optional.ofNullable(task.errorCode());
    }

    /**
     * The task's failure message; prose, never to be parsed.
     *
     * @return the message, or empty when the record carried none
     */
    public Optional<String> errorMessage() {
        return task == null ? Optional.empty() : Optional.ofNullable(task.errorMessage());
    }

    /**
     * Whether {@link #cost()} is final.
     *
     * @return true when the task has settled
     */
    public boolean settled() {
        return task != null && task.settled();
    }

    /**
     * The final charge once settled, otherwise the amount still held.
     *
     * @return the cost in USD, or empty when the record carried none
     */
    public Optional<BigDecimal> cost() {
        return task == null ? Optional.empty() : Optional.ofNullable(task.cost());
    }
}
