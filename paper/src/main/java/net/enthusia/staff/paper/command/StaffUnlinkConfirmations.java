package net.enthusia.staff.paper.command;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.enthusia.staff.domain.ports.DiscordModerationPersistenceStore.VersionedLink;

/** Bounded, per-actor/session confirmations. References are selectors, not bearer credentials. */
final class StaffUnlinkConfirmations {
    private static final int MAX_PENDING = 128;
    private static final Duration LIFETIME = Duration.ofSeconds(45);
    private final Clock clock;
    private final Map<UUID, Request> requests = new HashMap<>();

    StaffUnlinkConfirmations(Clock clock) {
        this.clock = clock;
    }

    synchronized Request begin(UUID actor, Object session, UUID target) {
        Instant now = clock.instant();
        requests.values().removeIf(request -> !request.running && !now.isBefore(request.expiresAt));
        if (requests.size() >= MAX_PENDING || requests.containsKey(actor)) {
            return null;
        }
        Request request = new Request(actor, session, target, UUID.randomUUID(), now.plus(LIFETIME));
        requests.put(actor, request);
        return request;
    }

    synchronized boolean ready(Request request, VersionedLink expected) {
        if (!current(request) || !clock.instant().isBefore(request.expiresAt)
                || request.expected != null || !request.target.equals(expected.link().minecraftPlayerId())) {
            return false;
        }
        request.expected = expected;
        return true;
    }

    synchronized Request take(UUID actor, Object session, UUID target, UUID reference) {
        Request request = requests.get(actor);
        if (request == null || request.session != session || request.running
                || request.expected == null || !request.target.equals(target)
                || !request.reference.equals(reference) || !clock.instant().isBefore(request.expiresAt)) {
            return null;
        }
        request.running = true;
        return request;
    }

    synchronized boolean current(Request request) {
        return requests.get(request.actor) == request;
    }

    synchronized boolean canExecute(Request request) {
        return current(request) && request.running && clock.instant().isBefore(request.expiresAt);
    }

    synchronized void finish(Request request) {
        requests.remove(request.actor, request);
    }

    synchronized void disconnect(UUID actor, Object session) {
        Request request = requests.get(actor);
        if (request != null && request.session == session) {
            finish(request);
        }
    }

    static final class Request {
        final UUID actor;
        final Object session;
        final UUID target;
        final UUID reference;
        final Instant expiresAt;
        private VersionedLink expected;
        private boolean running;

        Request(UUID actor, Object session, UUID target, UUID reference, Instant expiresAt) {
            this.actor = actor;
            this.session = session;
            this.target = target;
            this.reference = reference;
            this.expiresAt = expiresAt;
        }

        VersionedLink expected() {
            return expected;
        }
    }
}
