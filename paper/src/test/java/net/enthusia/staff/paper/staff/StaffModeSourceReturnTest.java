package net.enthusia.staff.paper.staff;

import static net.enthusia.staff.paper.staff.StaffModeRecoveryFixture.NOW;
import static net.enthusia.staff.paper.staff.StaffModeRecoveryFixture.PLAYER_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.enthusia.staff.domain.staff.StaffSessionSnapshot;
import net.enthusia.staff.domain.staff.StaffSessionState;
import net.kyori.adventure.text.Component;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.junit.jupiter.api.Test;

class StaffModeSourceReturnTest {
    private static final UUID SESSION = UUID.fromString("1a218695-40c2-4bbd-9aba-cdce6accff55");
    private static final UUID TRANSFER = UUID.fromString("9d66a73b-4647-4cf5-9117-a9dd53db028f");
    private static final String HUB = "TEST";
    private static final long DETACHED_REVISION = 8L;

    @Test
    void unrelatedDuplicateOrPostRestartMessagesCannotOpenStaffMode() throws Exception {
        var fixture = detachedSource();
        assertFalse(fixture.manager.resumeFailedHandoff(PLAYER_ID, SESSION, 9, TRANSFER).join());
        assertFalse(fixture.manager.resumeFailedHandoff(PLAYER_ID, TRANSFER, 8, TRANSFER).join());
        assertFalse(fixture.manager.resumeFailedHandoff(PLAYER_ID, SESSION, 8, SESSION).join());
        assertFalse(resume(new StaffModeRecoveryFixture()).join());
        var first = resume(fixture);
        var duplicate = resume(fixture);
        fixture.runEntityTasks();
        assertFalse(duplicate.join());
        assertEquals(1, fixture.workers.queued.size());
        assertFalse(fixture.manager.authorityActive(PLAYER_ID));
        fixture.workers.runNext();
        assertFalse(first.join(), "a failed database fence is not an ACK");
        assertEquals(1, fixture.sourceReclaims);
        assertFalse(resume(fixture).join(), "a consumed receipt cannot be reused");
        assertFalse(fixture.manager.transitioning(PLAYER_ID));
        assertFalse(fixture.manager.authorityActive(PLAYER_ID));
    }

    @Test
    void sameUuidDifferentEntityExpiredOrForeignSourceCannotReturn() throws Exception {
        var fixture = detachedSource();
        StaffModeSourceReturn receipt = receipts(fixture).get(PLAYER_ID);
        assertTrue(receipt.stillHere(fixture.player, NOW.plusSeconds(12)));
        assertFalse(receipt.stillHere(new StaffModeRecoveryFixture().player, NOW));
        assertFalse(receipt.stillHere(fixture.player, NOW.plusSeconds(60)));
        assertFalse(receipt.matches(PLAYER_ID, SESSION, DETACHED_REVISION, TRANSFER, "SMP"));
        assertFalse(receipt.matches(TRANSFER, SESSION, DETACHED_REVISION, TRANSFER, HUB));
    }

    @Test
    void authorizationAndPossessionsAreCheckedBeforeTouchingStorage() throws Exception {
        var fixture = detachedSource();
        fixture.moderator = false;
        assertRejectedBeforeStorage(fixture);
        fixture.moderator = true;
        fixture.online = false;
        assertRejectedBeforeStorage(fixture);
        fixture.online = true;
        fixture.experience++;
        assertRejectedBeforeStorage(fixture);
        fixture.experience--;
        fixture.contents[7] = fixture.ordinaryItem;
        assertRejectedBeforeStorage(fixture);
        assertEquals(0, fixture.sourceReclaims);
    }

    @Test
    void disconnectAfterCommitReleasesOnlyTheUnappliedReturn() throws Exception {
        var fixture = detachedSource();
        fixture.returnClaim = session(9);
        var result = resume(fixture);
        fixture.runEntityTasks();
        fixture.workers.runNext();
        assertFalse(result.isDone(), "claim is not runtime activation");
        fixture.online = false;
        fixture.runEntityTasks();
        fixture.workers.runNext();
        assertFalse(result.join());
        assertEquals(1, fixture.sourceReclaims);
        assertEquals(1, fixture.sourceReleases);
        assertFalse(fixture.manager.authorityActive(PLAYER_ID));
        assertFalse(fixture.manager.transitioning(PLAYER_ID));
    }

    @Test
    void inventoryDriftDuringDatabaseWaitIsNeverOverwritten() throws Exception {
        var fixture = detachedSource();
        fixture.returnClaim = session(9);
        var result = resume(fixture);
        fixture.runEntityTasks();
        fixture.workers.runNext();
        fixture.contents[4] = fixture.ordinaryItem;
        fixture.runEntityTasks();
        fixture.workers.runNext();
        assertFalse(result.join());
        assertEquals(1, fixture.sourceReleases);
        org.junit.jupiter.api.Assertions.assertSame(fixture.ordinaryItem, fixture.contents[4]);
    }

    @Test
    void lateCancelOrMismatchedStoreResultCannotClearAnotherTransferOrActivate() throws Exception {
        var fixture = detachedSource();
        assertTrue(fixture.manager.cancelBackendHandoffResume(PLAYER_ID, SESSION));
        assertTrue(fixture.manager.active(PLAYER_ID));
        assertFalse(fixture.manager.authorityActive(PLAYER_ID));
        fixture.returnClaim = session(11);
        var result = resume(fixture);
        fixture.runEntityTasks();
        fixture.workers.runNext();
        assertFalse(result.join());
        assertTrue(fixture.globalTasks.isEmpty());
        assertFalse(fixture.manager.authorityActive(PLAYER_ID));
        assertEquals(0, fixture.sourceReleases);
    }

    @Test
    void reconnectWaitsForOldReleaseAndOldCallbackCannotClearNewRecovery() throws Exception {
        var fixture = detachedSource();
        fixture.returnClaim = session(9);
        var result = resume(fixture);
        fixture.runEntityTasks();
        fixture.workers.runNext();
        fixture.manager.onQuit(new PlayerQuitEvent(fixture.player, (Component) null,
                PlayerQuitEvent.QuitReason.DISCONNECTED));
        fixture.moderator = false;
        fixture.manager.onJoin(new PlayerJoinEvent(fixture.player, (Component) null));
        fixture.workers.runNext();
        assertEquals(0, fixture.recoveryReads, "new attempt must not observe the transient source claim");
        assertTrue(fixture.recoveryGate().retryable(PLAYER_ID));
        fixture.runEntityTasks();
        Object newer = fixture.recoveryGate().attempt(PLAYER_ID);
        fixture.workers.runNext();
        assertFalse(result.join());
        assertEquals(1, fixture.sourceReleases);
        assertTrue(fixture.recoveryGate().owns(PLAYER_ID, newer));
        assertFalse(fixture.manager.authorityActive(PLAYER_ID));
        // Once compensated, the existing reconnect path sees the detached lease and applies
        // its normal rank-loss policy, not the stale return's activation.
        fixture.durableSession = fixture.detachedSession();
        fixture.workers.runNext();
        fixture.runEntityTasks();
        fixture.workers.runNext();
        fixture.runEntityTasks();
        assertEquals(1, fixture.recoveryReads);
        assertTrue(fixture.closed);
        assertFalse(fixture.manager.transitioning(PLAYER_ID));
    }

    @Test
    void rejectedCompensationQueueRetriesOnlyOffThePlayerThread() throws Exception {
        var fixture = detachedSource();
        fixture.returnClaim = session(9);
        var result = resume(fixture);
        fixture.runEntityTasks();
        fixture.workers.runNext();
        fixture.workers.rejectNext = 2;
        fixture.online = false;
        fixture.runEntityTasks();
        assertEquals(0, fixture.sourceReleases);
        assertEquals(1, fixture.workers.queued.size());
        assertFalse(result.isDone());
        fixture.workers.runNext();
        assertFalse(result.join());
        assertEquals(1, fixture.sourceReleases);
        assertFalse(fixture.manager.authorityActive(PLAYER_ID));
        assertFalse(fixture.manager.transitioning(PLAYER_ID));
    }

    @Test
    void fullySaturatedQueueDefersExactReleaseUntilReconnectInsteadOfGrantingAuthority() throws Exception {
        var fixture = detachedSource();
        fixture.returnClaim = session(9);
        var result = resume(fixture);
        fixture.runEntityTasks();
        fixture.workers.runNext();
        fixture.workers.rejectNext = 20;
        fixture.online = false;
        fixture.runEntityTasks();
        assertFalse(result.join());
        assertEquals(17, fixture.workers.rejectNext, "three attempts, not an unbounded retry");
        assertTrue(fixture.recoveryGate().retryable(PLAYER_ID));
        assertFalse(fixture.manager.authorityActive(PLAYER_ID));
        assertEquals(0, fixture.sourceReleases);
        fixture.manager.onQuit(new PlayerQuitEvent(fixture.player, (Component) null,
                PlayerQuitEvent.QuitReason.DISCONNECTED));
        fixture.workers.rejectNext = 0;
        fixture.online = true;
        fixture.moderator = false;
        fixture.durableSession = fixture.detachedSession();
        fixture.manager.onJoin(new PlayerJoinEvent(fixture.player, (Component) null));
        fixture.workers.runNext();
        assertEquals(1, fixture.sourceReleases);
        assertEquals(1, fixture.recoveryReads);
        fixture.runEntityTasks();
        fixture.workers.runNext();
        fixture.runEntityTasks();
        assertTrue(fixture.closed);
        assertFalse(fixture.manager.transitioning(PLAYER_ID));
        assertFalse(fixture.manager.authorityActive(PLAYER_ID));
    }

    @Test
    void transientStoreFailureDoesNotPublishAuthorityOrRetryAsFreshEntry() throws Exception {
        var fixture = detachedSource();
        fixture.failRead = true;
        var result = resume(fixture);
        fixture.runEntityTasks();
        fixture.workers.runNext();
        assertFalse(result.join());
        assertFalse(fixture.manager.authorityActive(PLAYER_ID));
        assertTrue(fixture.workers.queued.isEmpty());
        assertFalse(fixture.manager.transitioning(PLAYER_ID));
    }

    @Test
    void disabledStoreOrCancelledWaitDoesNotGrantAuthority() throws Exception {
        var fixture = detachedSource();
        fixture.storageAvailable = false;
        var result = resume(fixture);
        fixture.runEntityTasks();
        fixture.workers.runNext();
        assertFalse(result.join());
        assertFalse(fixture.manager.authorityActive(PLAYER_ID));
        assertEquals(0, fixture.sourceReclaims);
        var cancelled = detachedSource();
        var late = resume(cancelled);
        cancelled.runEntityTasks();
        assertTrue(late.cancel(false));
        cancelled.workers.runNext();
        assertEquals(0, cancelled.sourceReclaims);
        assertFalse(cancelled.manager.transitioning(PLAYER_ID));
    }

    private static void assertRejectedBeforeStorage(StaffModeRecoveryFixture fixture) {
        var result = resume(fixture);
        fixture.runEntityTasks();
        assertFalse(result.join());
        assertTrue(fixture.workers.queued.isEmpty());
        assertFalse(fixture.manager.authorityActive(PLAYER_ID));
    }

    private static CompletableFuture<Boolean> resume(StaffModeRecoveryFixture fixture) {
        return fixture.manager.resumeFailedHandoff(PLAYER_ID, SESSION, DETACHED_REVISION, TRANSFER);
    }

    private static StaffSessionSnapshot session(long revision) {
        return new StaffSessionSnapshot(SESSION, PLAYER_ID, HUB, StaffSessionState.ACTIVE, true, 1,
                "a".repeat(64), new byte[]{1, 2, 3}, NOW, revision);
    }

    private static StaffModeRecoveryFixture detachedSource() throws Exception {
        var fixture = new StaffModeRecoveryFixture();
        fixture.moderator = true;
        fixture.clearInventory();
        fixture.durableSession = session(7);
        var receipts = receipts(fixture);
        Set<UUID> gaps = handoffGaps(fixture);
        fixture.entityTasks.addLast(() -> {
            gaps.add(PLAYER_ID);
            receipts.put(PLAYER_ID, new StaffModeSourceReturn(fixture.player, fixture.durableSession, TRANSFER, NOW));
        });
        fixture.runEntityTasks();
        return fixture;
    }

    @SuppressWarnings("unchecked")
    private static Map<UUID, StaffModeSourceReturn> receipts(StaffModeRecoveryFixture fixture) throws Exception {
        return fixture.field("sourceReturns", Map.class);
    }

    @SuppressWarnings("unchecked")
    private static Set<UUID> handoffGaps(StaffModeRecoveryFixture fixture) throws Exception {
        return fixture.field("handoffGaps", Set.class);
    }
}
