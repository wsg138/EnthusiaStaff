package net.enthusia.staff.paper.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import net.enthusia.staff.domain.moderation.DiscordMinecraftLink;
import net.enthusia.staff.domain.moderation.DiscordMinecraftLinkSource;
import net.enthusia.staff.domain.moderation.DiscordUserId;
import net.enthusia.staff.domain.moderation.ModerationSubjectId;
import net.enthusia.staff.domain.ports.DiscordModerationPersistenceStore.VersionedLink;
import org.junit.jupiter.api.Test;

class StaffUnlinkConfirmationsTest {
    private final MutableClock clock = new MutableClock();
    private final StaffUnlinkConfirmations confirmations = new StaffUnlinkConfirmations(clock);

    @Test
    void confirmationIsActorSessionTargetAndReferenceBoundAndSingleUse() {
        UUID actor = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        Object session = new Object();
        var request = confirmations.begin(actor, session, target);
        assertNotNull(request);
        assertNull(confirmations.begin(actor, session, target));
        assertNull(confirmations.take(actor, session, target, request.reference));
        assertFalse(confirmations.ready(request, linked(UUID.randomUUID())));
        var expected = linked(target);
        assertTrue(confirmations.ready(request, expected));
        assertFalse(confirmations.ready(request, linked(target)));
        assertNull(confirmations.take(UUID.randomUUID(), session, target, request.reference));
        assertNull(confirmations.take(actor, new Object(), target, request.reference));
        assertNull(confirmations.take(actor, session, UUID.randomUUID(), request.reference));
        assertNull(confirmations.take(actor, session, target, UUID.randomUUID()));
        assertSame(request, confirmations.take(actor, session, target, request.reference));
        assertEquals(expected.linkId(), request.expected().linkId());
        assertEquals(0, request.expected().revision());
        assertTrue(confirmations.canExecute(request));
        assertNull(confirmations.take(actor, session, target, request.reference));
        confirmations.disconnect(actor, session);
        assertFalse(confirmations.canExecute(request));
        var replacement = confirmations.begin(actor, new Object(), target);
        assertNotNull(replacement);
        confirmations.finish(request);
        assertTrue(confirmations.current(replacement));
    }

    @Test
    void expiryPreventsConfirmationAndLateExecution() {
        UUID actor = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        Object session = new Object();
        var request = confirmations.begin(actor, session, target);
        assertTrue(confirmations.ready(request, linked(target)));
        clock.now = clock.now.plusSeconds(44);
        assertSame(request, confirmations.take(actor, session, target, request.reference));
        clock.now = clock.now.plusSeconds(1);
        assertFalse(confirmations.canExecute(request));
        confirmations.finish(request);
        var replacement = confirmations.begin(actor, session, target);
        assertTrue(confirmations.ready(replacement, linked(target)));
        clock.now = clock.now.plusSeconds(45);
        assertNull(confirmations.take(actor, session, target, replacement.reference));
        assertNotNull(confirmations.begin(actor, session, target));
    }

    @Test
    void pendingStateHasAFixedCapacityAndPrunesExpiredEntries() {
        Object session = new Object();
        UUID target = UUID.randomUUID();
        for (int i = 0; i < 128; i++) {
            assertNotNull(confirmations.begin(UUID.randomUUID(), session, target));
        }
        assertNull(confirmations.begin(UUID.randomUUID(), new Object(), UUID.randomUUID()));
        clock.now = clock.now.plusSeconds(45);
        assertNotNull(confirmations.begin(UUID.randomUUID(), new Object(), UUID.randomUUID()));
    }

    private VersionedLink linked(UUID target) {
        return new VersionedLink(UUID.randomUUID(), new ModerationSubjectId(UUID.randomUUID()),
                new DiscordMinecraftLink(new DiscordUserId("123456789012345678"), target, clock.instant(),
                        Optional.empty(), DiscordMinecraftLinkSource.DISCORD_CODE), 0, false);
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
