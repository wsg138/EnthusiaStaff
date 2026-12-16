package net.enthusia.staff.velocity;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import net.enthusia.staff.protocol.ProtocolEnvelope;

/** A transport ACK alone can mean an older Paper recorded an unknown message, not that Staff Mode resumed. */
final class StaffModeReturnReceipts {
    private static final String RETURN_APPLIED = "STAFF_MODE_HANDOFF_RETURN_APPLIED";
    private final ConcurrentHashMap<String, Expectation> waiting = new ConcurrentHashMap<>();

    /** The request UUID binds the receipt to one RETURN, not just the same player or session. */
    boolean sendAndConfirm(String source, Predicate<UUID> send) {
        UUID requestId = UUID.randomUUID();
        String key = requestId.toString();
        var expected = new Expectation(source, new AtomicBoolean());
        if (waiting.putIfAbsent(key, expected) != null) {
            return false;
        }
        try {
            // Both frames use the same ordered stream. Paper writes the receipt before its ACK.
            return send.test(requestId) && expected.applied().get();
        } finally {
            waiting.remove(key, expected);
        }
    }

    /** Called only for authenticated Paper peers. Never grants authority or starts a handoff. */
    boolean accept(ProtocolEnvelope envelope) {
        if (!RETURN_APPLIED.equals(envelope.messageType())) {
            return false;
        }
        Expectation expected = waiting.get(envelope.payloadJson());
        if (expected != null && expected.source().equals(envelope.serverId())) {
            expected.applied().set(true);
        }
        return true;
    }

    private record Expectation(String source, AtomicBoolean applied) {
    }
}
