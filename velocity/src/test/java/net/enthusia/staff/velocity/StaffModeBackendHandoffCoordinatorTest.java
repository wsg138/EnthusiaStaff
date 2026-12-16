package net.enthusia.staff.velocity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.enthusia.staff.domain.staff.StaffSessionOwnership;
import net.enthusia.staff.domain.staff.StaffSessionSnapshot;
import net.enthusia.staff.domain.staff.StaffSessionState;
import net.enthusia.staff.protocol.PersistentChannelServer;
import net.enthusia.staff.protocol.ProtocolEnvelope;
import org.junit.jupiter.api.Test;

class StaffModeBackendHandoffCoordinatorTest {
    private static final UUID PLAYER = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID SESSION = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID TRANSFER = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final String SMP = "SMP";
    private static final String HUB = "HUB";
    private static final String RETURN_APPLIED = "STAFF_MODE_HANDOFF_RETURN_APPLIED";
    private final StaffModeReturnReceipts receipts = new StaffModeReturnReceipts();

    @Test
    void sourceLifecycleFailureNeverDeniesBackendTravel() {
        FakeTransport transport = new FakeTransport();
        transport.statuses.put(
                StaffModeBackendHandoffCoordinator.EXIT_REQUEST,
                PersistentChannelServer.DeliveryStatus.REJECTED
        );
        var coordinator = coordinator(transport);

        var decision = coordinator.transfer(PLAYER, session(), SMP, HUB, TRANSFER);

        assertTrue(decision.allowed());
        assertTrue(transport.types.equals(List.of(
                StaffModeBackendHandoffCoordinator.EXIT_REQUEST,
                StaffModeBackendHandoffCoordinator.PREPARE_RESUME
        )));
    }

    @Test
    void destinationPrepareFailureNeverDeniesBackendTravel() {
        FakeTransport transport = new FakeTransport();
        transport.statuses.put(
                StaffModeBackendHandoffCoordinator.PREPARE_RESUME,
                PersistentChannelServer.DeliveryStatus.REJECTED
        );

        var decision = coordinator(transport).transfer(PLAYER, session(), SMP, HUB, TRANSFER);

        assertTrue(decision.allowed());
        assertTrue(transport.types.equals(List.of(
                StaffModeBackendHandoffCoordinator.EXIT_REQUEST,
                StaffModeBackendHandoffCoordinator.PREPARE_RESUME
        )));
    }

    @Test
    void unavailableControlChannelStillAllowsBackendTravel() {
        var coordinator = new StaffModeBackendHandoffCoordinator(() -> null, ignored -> Optional.of(session()));

        var decision = coordinator.transfer(PLAYER, session(), SMP, HUB, TRANSFER);

        assertTrue(decision.allowed());
    }

    @Test
    void nonOwnerLifecycleStateDoesNotBlockBackendTravel() {
        FakeTransport transport = new FakeTransport();
        StaffSessionSnapshot recovery = new StaffSessionSnapshot(
                SESSION,
                PLAYER,
                HUB,
                StaffSessionState.RECOVERY_REQUIRED,
                true,
                1,
                "a".repeat(64),
                new byte[]{1},
                Instant.parse("2026-10-01T00:00:00Z"),
                7L
        );

        var decision = coordinator(transport).transfer(PLAYER, recovery, SMP, HUB, TRANSFER);

        assertTrue(decision.allowed());
        assertTrue(transport.types.isEmpty());
    }

    @Test
    void failedConnectionCanStillRequestDestinationCancelAndSourceRollback() {
        FakeTransport transport = new FakeTransport();

        var decision = coordinator(transport).recoverFailedConnection(PLAYER, SMP, HUB, TRANSFER);

        assertFalse(decision.allowed());
        assertTrue(transport.types.equals(List.of(
                StaffModeBackendHandoffCoordinator.CANCEL_RESUME,
                StaffModeBackendHandoffCoordinator.ROLLBACK_RESUME
        )));
    }

    @Test
    void failedTransferCanReturnOnlyTheVerifiedDetachedLeaseToItsOriginalBackend() throws Exception {
        var channel = new FakeTransport();
        var coordinator = coordinator(channel);
        var pending = pending(new AtomicBoolean(true));
        channel.onReturn = requestId -> receipts.accept(receipt(HUB, RETURN_APPLIED, requestId));
        assertTrue(coordinator.returnDetachedSource(pending, "hub", detached(), receipts));
        assertEquals(List.of(StaffModeBackendHandoffCoordinator.CANCEL_RESUME,
                StaffModeBackendHandoffCoordinator.RETURN_SOURCE), channel.types);
        assertEquals(List.of(SMP, HUB), channel.backends);
        var payload = new com.fasterxml.jackson.databind.ObjectMapper().readTree(channel.lastPayload);
        assertEquals(PLAYER.toString(), payload.get("playerId").asText());
        assertEquals(TRANSFER.toString(), payload.get("transferId").asText());
        assertEquals(SESSION.toString(), payload.get("sessionId").asText());
        assertEquals(8L, payload.get("revision").asLong());
        assertEquals(4, payload.size(), "No inventory, checksums or controller credentials on the wire");
    }

    @Test
    void staleOrForeignLeasesAndOtherConnectionsCannotAuthorizeAReturn() {
        var channel = new FakeTransport();
        var coordinator = coordinator(channel);
        var pending = pending(new AtomicBoolean(true));
        assertFalse(coordinator.returnDetachedSource(pending, null, detached(), receipts));
        assertFalse(coordinator.returnDetachedSource(pending, SMP, detached(), receipts));
        assertFalse(coordinator.returnDetachedSource(pending, HUB, session(), receipts));
        assertFalse(coordinator.returnDetachedSource(pending(new AtomicBoolean(false)), HUB, detached(), receipts));
        var active = StaffSessionState.ACTIVE;
        for (var mismatch : List.of(
                candidate(TRANSFER, PLAYER, active, 8, "a"),
                candidate(SESSION, TRANSFER, active, 8, "a"),
                candidate(SESSION, PLAYER, active, 9, "a"),
                candidate(SESSION, PLAYER, active, 8, "b"),
                candidate(SESSION, PLAYER, StaffSessionState.EXITING, 8, "a"),
                candidate(SESSION, PLAYER, StaffSessionState.RECOVERY_REQUIRED, 8, "a"))) {
            assertFalse(coordinator.returnDetachedSource(pending, HUB, mismatch, receipts));
        }
        assertTrue(channel.types.isEmpty());
    }

    @Test
    void changingConnectionsDuringCancellationCannotReopenSource() {
        var current = new AtomicBoolean(true);
        var channel = new FakeTransport();
        channel.onSend = () -> current.set(false);
        assertFalse(coordinator(channel).returnDetachedSource(pending(current), HUB, detached(), receipts));
        assertEquals(List.of(StaffModeBackendHandoffCoordinator.CANCEL_RESUME), channel.types);
    }

    @Test
    void genericAckAndUnrelatedReadinessCannotConfirmSourceActivation() {
        var channel = new FakeTransport();
        var pending = pending(new AtomicBoolean(true));
        var coordinator = coordinator(channel);
        // Old Paper records unknown messages in its generic inbox and sends an ordinary ACK.
        assertFalse(coordinator.returnDetachedSource(pending, HUB, detached(), receipts));
        channel.onReturn = requestId -> {
            assertFalse(receipts.accept(receipt(HUB, "STAFF_MODE_READY", requestId)));
            assertTrue(receipts.accept(receipt(SMP, RETURN_APPLIED, requestId)));
            assertTrue(receipts.accept(receipt(HUB, RETURN_APPLIED, TRANSFER)));
        };
        assertFalse(coordinator.returnDetachedSource(pending, HUB, detached(), receipts));
        assertFalse(channel.types.contains(StaffModeBackendHandoffCoordinator.ROLLBACK_RESUME));
    }

    @Test
    void lateOrConcurrentReceiptCannotConfirmAnotherAttemptOnTheSameBackend() {
        var first = new AtomicReference<UUID>();
        assertFalse(receipts.sendAndConfirm(HUB, requestId -> {
            first.set(requestId);
            assertFalse(receipts.sendAndConfirm(HUB, second -> {
                receipts.accept(receipt(HUB, RETURN_APPLIED, requestId));
                return true;
            }));
            // No ACK for the first request, despite its valid typed receipt.
            return false;
        }));
        assertFalse(receipts.sendAndConfirm(HUB, next -> {
            receipts.accept(receipt(HUB, RETURN_APPLIED, first.get()));
            return true;
        }));
    }

    @Test
    void sourceConnectionMustStillMatchAfterAnOtherwiseConfirmedReturn() {
        var channel = new FakeTransport();
        var connected = new AtomicBoolean(true);
        channel.onReturn = requestId -> {
            receipts.accept(receipt(HUB, RETURN_APPLIED, requestId));
            connected.set(false);
        };
        assertFalse(coordinator(channel).returnDetachedSource(pending(connected), HUB, detached(), receipts));
    }

    private static ProtocolEnvelope receipt(String backend, String type, UUID requestId) {
        return new ProtocolEnvelope(1, UUID.randomUUID(), backend, type, 1L, "nonce", requestId.toString(), "mac");
    }

    @Test
    void rejectedOrUnavailableBackendFailsClosedWithoutFallingBackToOrdinaryEntry() {
        var channel = new FakeTransport();
        var pending = pending(new AtomicBoolean(true));
        channel.statuses.put(StaffModeBackendHandoffCoordinator.RETURN_SOURCE,
                PersistentChannelServer.DeliveryStatus.REJECTED);
        assertFalse(coordinator(channel).returnDetachedSource(pending, HUB, detached(), receipts));
        assertFalse(channel.types.contains(StaffModeBackendHandoffCoordinator.ROLLBACK_RESUME));
        assertFalse(coordinator(null).returnDetachedSource(pending, HUB, detached(), receipts));
    }

    private static StaffModeHandoffTracker.Pending pending(AtomicBoolean connected) {
        var tracker = new StaffModeHandoffTracker();
        var begin = Instant.EPOCH;
        tracker.begin(PLAYER, HUB, SMP, TRANSFER,
                new StaffModeHandoffTracker.SourceLease(SESSION, 7, session().checksum(), connected::get), begin);
        return tracker.claimTimedOut(PLAYER, TRANSFER, begin.plusSeconds(12)).orElseThrow();
    }

    private static StaffSessionSnapshot detached() {
        return candidate(SESSION, PLAYER, StaffSessionState.ACTIVE, 8, "a");
    }

    private static StaffSessionSnapshot candidate(
            UUID session, UUID player, StaffSessionState state, long revision, String seed
    ) {
        return new StaffSessionSnapshot(session, player, StaffSessionOwnership.DETACHED_SERVER_ID, state, true, 1,
                seed.repeat(64), new byte[]{1}, Instant.EPOCH, revision);
    }

    @Test
    void destinationRetryUsesPreparedTransferIdentity() {
        FakeTransport transport = new FakeTransport();

        assertTrue(coordinator(transport).retryDestination(PLAYER, HUB, TRANSFER));
        assertTrue(transport.types.equals(List.of(StaffModeBackendHandoffCoordinator.ROLLBACK_RESUME)));
    }

    private static StaffModeBackendHandoffCoordinator coordinator(FakeTransport transport) {
        return new StaffModeBackendHandoffCoordinator(() -> transport, ignored -> Optional.of(session()));
    }

    private static StaffSessionSnapshot session() {
        return new StaffSessionSnapshot(
                SESSION,
                PLAYER,
                SMP,
                StaffSessionState.ACTIVE,
                true,
                1,
                "a".repeat(64),
                new byte[]{1},
                Instant.parse("2026-10-01T00:00:00Z"),
                7L
        );
    }

    private static final class FakeTransport implements StaffModeBackendHandoffCoordinator.Transport {
        private final Map<String, PersistentChannelServer.DeliveryStatus> statuses = new HashMap<>();
        private final List<String> types = new ArrayList<>();
        private final List<String> backends = new ArrayList<>();
        private String lastPayload;
        private Runnable onSend = () -> { };
        private Consumer<UUID> onReturn = ignored -> { };

        @Override
        public Set<String> connectedServers() {
            return Set.of(SMP, HUB);
        }

        @Override
        public PersistentChannelServer.DeliveryStatus send(
                String backendId,
                UUID messageId,
                String messageType,
                String payload,
                Duration timeout
        ) {
            types.add(messageType);
            backends.add(backendId);
            lastPayload = payload;
            onSend.run();
            if (StaffModeBackendHandoffCoordinator.RETURN_SOURCE.equals(messageType)) {
                onReturn.accept(messageId);
            }
            return statuses.getOrDefault(messageType, PersistentChannelServer.DeliveryStatus.ACKNOWLEDGED);
        }
    }
}
