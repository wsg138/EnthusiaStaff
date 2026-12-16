package net.enthusia.staff.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import net.enthusia.staff.protocol.ProtocolEnvelope;
import org.junit.jupiter.api.Test;

class PaperStaffModeHandoffHandlerTest {
    private static final UUID PLAYER = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID SESSION = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID TRANSFER = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final long REVISION = 7L;
    private static final String RETURN_BACKEND = "TEMP";

    @Test
    void exitRequestPassesExpectedSessionFence() {
        RecordingOperations operations = new RecordingOperations();
        PaperStaffModeHandoffHandler handler = new PaperStaffModeHandoffHandler(new ObjectMapper(), operations);

        assertTrue(handler.handle(envelope(
                PaperStaffModeHandoffHandler.EXIT_REQUEST,
                exitPayload()
        )));
        assertTrue(operations.closed);
    }

    @Test
    void sourceReturnRequiresAnExactDetachedLeaseAndNeverFallsBackToFreshEntry() {
        RecordingOperations operations = new RecordingOperations();
        var handler = new PaperStaffModeHandoffHandler(new ObjectMapper(), operations);
        String type = PaperStaffModeHandoffHandler.RETURN_SOURCE;
        assertTrue(handler.handles(envelope(type, exitPayload())));
        assertTrue(handler.handle(envelope(type, exitPayload())));
        assertFalse(handler.handle(envelope(type, transferPayload())));
        assertFalse(handler.handle(envelope(type, exitPayload().replace(SESSION.toString(), PLAYER.toString()))));
        assertFalse(handler.handle(envelope(type, exitPayload().replace(":7,", ":7.5,"))));
        assertFalse(handler.handle(envelope(type, exitPayload().replace(":7,", ":6,"))));
        operations.accept = false;
        assertFalse(handler.handle(envelope(type, exitPayload())));
        assertFalse(operations.rolledBack.get());
        assertFalse(operations.closed);
    }

    @Test
    void onlyAppliedSourceReturnReportsItsExactRequestBeforeAcknowledgement() {
        var json = new ObjectMapper();
        var ops = new RecordingOperations();
        var handler = new PaperNetworkMessageHandler(json, Clock.systemUTC(), ignored -> { }, ignored -> true,
                ignored -> { }, new PaperStaffModeHandoffHandler(json, ops));
        var messages = new ArrayList<String>();
        handler.bindReturnReceipt((type, payload) -> messages.add(type + ":" + payload));
        var request = envelope(PaperStaffModeHandoffHandler.RETURN_SOURCE, exitPayload());
        // Handoff control messages never use the generic durable inbox.
        assertTrue(handler.handle(null, RETURN_BACKEND, envelope(PaperStaffModeHandoffHandler.EXIT_REQUEST, exitPayload())));
        assertTrue(messages.isEmpty());
        assertTrue(handler.handle(null, RETURN_BACKEND, request));
        assertEquals(List.of("STAFF_MODE_HANDOFF_RETURN_APPLIED:" + request.messageId()), messages);
        ops.accept = false;
        assertFalse(handler.handle(null, RETURN_BACKEND, envelope(PaperStaffModeHandoffHandler.RETURN_SOURCE, exitPayload())));
        assertFalse(handler.handle(null, RETURN_BACKEND, envelope(PaperStaffModeHandoffHandler.RETURN_SOURCE, "{}")));
        ops.returnFuture = new ImmediateTimeoutFuture();
        assertFalse(handler.handle(null, RETURN_BACKEND, envelope(PaperStaffModeHandoffHandler.RETURN_SOURCE, exitPayload())));
        assertTrue(ops.returnFuture.isCancelled());
        assertEquals(1, messages.size());
    }

    @Test
    void prepareAndRollbackUseTransferIdentity() {
        RecordingOperations operations = new RecordingOperations();
        PaperStaffModeHandoffHandler handler = new PaperStaffModeHandoffHandler(new ObjectMapper(), operations);
        String payload = transferPayload();

        assertTrue(handler.handle(envelope(PaperStaffModeHandoffHandler.PREPARE_RESUME, payload)));
        assertTrue(handler.handle(envelope(PaperStaffModeHandoffHandler.CANCEL_RESUME, payload)));
        assertTrue(handler.handle(envelope(PaperStaffModeHandoffHandler.ROLLBACK_RESUME, payload)));
        assertTrue(operations.prepared.get());
        assertTrue(operations.cancelled.get());
        assertTrue(operations.rolledBack.get());
    }

    @Test
    void malformedOrRejectedCommandsAreNotAcknowledged() {
        RecordingOperations operations = new RecordingOperations();
        operations.accept = false;
        PaperStaffModeHandoffHandler handler = new PaperStaffModeHandoffHandler(new ObjectMapper(), operations);

        assertFalse(handler.handle(envelope(PaperStaffModeHandoffHandler.PREPARE_RESUME, "{}")));
        assertFalse(handler.handle(envelope(
                PaperStaffModeHandoffHandler.PREPARE_RESUME,
                transferPayload()
        )));
    }

    @Test
    void timedOutExitStillAcknowledgesTransferWithoutCancellingRestore() {
        RecordingOperations operations = new RecordingOperations();
        ImmediateTimeoutFuture future = new ImmediateTimeoutFuture();
        operations.closeFuture = future;
        PaperStaffModeHandoffHandler handler = new PaperStaffModeHandoffHandler(new ObjectMapper(), operations);

        assertTrue(handler.handle(envelope(
                PaperStaffModeHandoffHandler.EXIT_REQUEST,
                exitPayload()
        )));
        assertFalse(future.isCancelled());
    }

    @Test
    void unrelatedMessagesAreNotClaimed() {
        PaperStaffModeHandoffHandler handler = new PaperStaffModeHandoffHandler(
                new ObjectMapper(), new RecordingOperations());

        assertFalse(handler.handles(envelope("FREEZE_CHANGED", "{}")));
    }

    private static String transferPayload() {
        return "{\"playerId\":\"" + PLAYER + "\",\"transferId\":\"" + TRANSFER + "\"}";
    }

    private static String exitPayload() {
        return "{\"playerId\":\"" + PLAYER + "\",\"sessionId\":\"" + SESSION
                + "\",\"revision\":" + REVISION + ",\"transferId\":\"" + TRANSFER + "\"}";
    }

    private static ProtocolEnvelope envelope(String type, String payload) {
        return new ProtocolEnvelope(
                1,
                UUID.randomUUID(),
                "VELOCITY",
                type,
                1L,
                "nonce",
                payload,
                "mac"
        );
    }

    private static final class ImmediateTimeoutFuture extends CompletableFuture<Boolean> {
        @Override
        public Boolean get(long timeout, TimeUnit unit)
                throws InterruptedException, ExecutionException, TimeoutException {
            throw new TimeoutException("synthetic timeout");
        }
    }

    private static final class RecordingOperations implements PaperStaffModeHandoffHandler.Operations {
        private boolean accept = true;
        private boolean closed;
        private CompletableFuture<Boolean> closeFuture;
        private CompletableFuture<Boolean> returnFuture;
        private final AtomicBoolean prepared = new AtomicBoolean();
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean rolledBack = new AtomicBoolean();

        @Override
        public CompletableFuture<Boolean> close(
                UUID playerId,
                UUID sessionId,
                long revision,
                UUID transferId
        ) {
            closed = PLAYER.equals(playerId) && SESSION.equals(sessionId)
                    && revision == REVISION && TRANSFER.equals(transferId);
            return closeFuture == null
                    ? CompletableFuture.completedFuture(accept && closed)
                    : closeFuture;
        }

        @Override
        public CompletableFuture<Boolean> resumeSource(UUID playerId, UUID sessionId, long revision, UUID transferId) {
            if (returnFuture != null) {
                return returnFuture;
            }
            return CompletableFuture.completedFuture(accept && PLAYER.equals(playerId) && SESSION.equals(sessionId)
                    && revision == REVISION && TRANSFER.equals(transferId));
        }

        @Override
        public boolean abortSource(UUID playerId, UUID transferId) {
            return accept && PLAYER.equals(playerId) && TRANSFER.equals(transferId);
        }

        @Override
        public boolean prepare(UUID playerId, UUID transferId) {
            prepared.set(PLAYER.equals(playerId) && TRANSFER.equals(transferId));
            return accept && prepared.get();
        }

        @Override
        public boolean cancel(UUID playerId, UUID transferId) {
            cancelled.set(PLAYER.equals(playerId) && TRANSFER.equals(transferId));
            return accept && cancelled.get();
        }

        @Override
        public CompletableFuture<Boolean> rollback(UUID playerId, UUID transferId) {
            rolledBack.set(PLAYER.equals(playerId) && TRANSFER.equals(transferId));
            return CompletableFuture.completedFuture(accept && rolledBack.get());
        }
    }
}
