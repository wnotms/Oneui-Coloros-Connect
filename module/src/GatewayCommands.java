package local.tabs9.opluscompat;

import java.util.Objects;

/** ETH2 replies contain no request ID. Keep one outstanding command per daemon socket.
 * The owning service serializes access and coalesces changes to the desired target. */
final class GatewayCommands<T> {
    private boolean awaiting;
    private T sent;
    private T applied;

    boolean begin(T desired) {
        if (awaiting || Objects.equals(applied, desired)) return false;
        awaiting = true;
        sent = desired;
        return true;
    }

    boolean awaitingReply() {
        return awaiting;
    }

    T acknowledge(boolean active) {
        if (!awaiting) throw new IllegalStateException("Unexpected gateway reply");
        T completed = sent;
        applied = active ? completed : null;
        awaiting = false;
        sent = null;
        return completed;
    }
}
