package net.enthusia.staff.velocity;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import net.enthusia.staff.domain.staff.StaffSessionOwnership;
import net.enthusia.staff.domain.staff.StaffSessionSnapshot;
import net.enthusia.staff.domain.staff.StaffSessionState;

final class StaffModeHandoffTracker {
    static final long TIMEOUT_SECONDS = 12L;

    private final ConcurrentHashMap<UUID, Pending> pending = new ConcurrentHashMap<>();

    boolean begin(
            UUID playerId,
            String source,
            String destination,
            UUID transferId,
            SourceLease lease,
            Instant now
    ) {
        Pending created = new Pending(
                playerId,
                source,
                destination,
                transferId,
                lease,
                0,
                now.plusSeconds(TIMEOUT_SECONDS)
        );
        return pending.putIfAbsent(playerId, created) == null;
    }

    boolean inProgress(UUID playerId) {
        return pending.containsKey(playerId);
    }

    boolean completeReady(UUID playerId, String readyBackend, String currentBackend) {
        Pending current = pending.get(playerId);
        if (current == null || readyBackend == null || currentBackend == null
                || !current.destination().equalsIgnoreCase(readyBackend)
                || !current.destination().equalsIgnoreCase(currentBackend)) {
            return false;
        }
        return pending.remove(playerId, current);
    }

    Optional<Pending> claimTimedOut(UUID playerId, UUID transferId, Instant now) {
        Pending current = pending.get(playerId);
        if (current == null || !current.transferId().equals(transferId)
                || current.deadline().isAfter(now)
                || !pending.remove(playerId, current)) {
            return Optional.empty();
        }
        return Optional.of(current);
    }

    void retry(Pending previous, Instant now) {
        pending.putIfAbsent(previous.playerId(), new Pending(
                previous.playerId(),
                previous.source(),
                previous.destination(),
                previous.transferId(),
                previous.lease(),
                previous.retryCount() + 1,
                now.plusSeconds(TIMEOUT_SECONDS)
        ));
    }

    void restore(Pending previous, Instant deadline) {
        pending.putIfAbsent(previous.playerId(), new Pending(
                previous.playerId(),
                previous.source(),
                previous.destination(),
                previous.transferId(),
                previous.lease(),
                previous.retryCount(),
                deadline
        ));
    }

    void clear(UUID playerId, UUID transferId) {
        pending.computeIfPresent(playerId, (ignored, current) ->
                current.transferId().equals(transferId) ? null : current);
    }

    // Keep a fence, not the potentially multi-megabyte inventory snapshot, across the timeout.
    record SourceLease(UUID sessionId, long revision, String checksum, BooleanSupplier stillConnected) {
        boolean matches(StaffSessionSnapshot detached) {
            return StaffSessionOwnership.detached(detached.serverId())
                    && detached.state() == StaffSessionState.ACTIVE
                    && sessionId.equals(detached.sessionId())
                    && revision + 1 == detached.revision()
                    && checksum.equals(detached.checksum());
        }
    }

    record Pending(
            UUID playerId,
            String source,
            String destination,
            UUID transferId,
            SourceLease lease,
            int retryCount,
            Instant deadline
    ) {
        boolean canReturn(String current, StaffSessionSnapshot detached) {
            return source.equalsIgnoreCase(current)
                    && playerId.equals(detached.staffId())
                    && lease.matches(detached)
                    && lease.stillConnected().getAsBoolean();
        }
    }
}
