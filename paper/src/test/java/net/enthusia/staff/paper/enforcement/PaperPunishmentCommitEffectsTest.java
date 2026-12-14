package net.enthusia.staff.paper.enforcement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import net.enthusia.staff.common.CaseId;
import net.enthusia.staff.domain.sanction.SanctionLength;
import net.enthusia.staff.domain.sanction.SanctionSpec;
import net.enthusia.staff.domain.sanction.SanctionType;
import org.junit.jupiter.api.Test;

class PaperPunishmentCommitEffectsTest {
    @Test
    void localCommitAndNetworkDeliveryShareOneOnlineEffectClaim() {
        var claims = new PaperPunishmentCommitEffects.DeliveryClaims();
        var now = java.time.Instant.parse("2026-10-01T03:00:00Z");
        var caseId = new net.enthusia.staff.common.CaseId("TESTCASE00000001");
        java.util.UUID first = java.util.UUID.randomUUID();
        java.util.UUID anotherAlt = java.util.UUID.randomUUID();
        assertTrue(claims.claim(caseId, first, now));
        assertFalse(claims.claim(caseId, first, now.plusSeconds(1)));
        assertTrue(claims.claim(caseId, anotherAlt, now.plusSeconds(1)),
                "two distinct targets in the same case must both receive online enforcement");
        assertFalse(claims.claim(caseId, anotherAlt, now.plusSeconds(120)));
        assertTrue(claims.claim(caseId, first, now.plusSeconds(301)));
    }
    @Test
    void verifiedRelinkReactivationIsNotSuppressedByPriorFiveMinuteCaseClaim() {
        var claims = new PaperPunishmentCommitEffects.DeliveryClaims();
        var firstIssuedAt = java.time.Instant.parse("2026-10-10T21:00:00Z");
        var target = java.util.UUID.randomUUID();
        var caseId = new net.enthusia.staff.common.CaseId("TESTCASE00000002");
        assertTrue(claims.claim(caseId, target, firstIssuedAt, firstIssuedAt));
        assertFalse(claims.claim(caseId, target, firstIssuedAt, firstIssuedAt.plusSeconds(5)),
                "duplicate delivery of one enforcement action must not cause another kick");
        var reactivatedAt = firstIssuedAt.plusSeconds(20);
        assertTrue(claims.claim(caseId, target, reactivatedAt, reactivatedAt),
                "a newly reactivated sanction must kick even with the same case and player");
        assertFalse(claims.claim(caseId, target, reactivatedAt, reactivatedAt.plusSeconds(1)));
        assertFalse(claims.claim(caseId, target, firstIssuedAt, reactivatedAt.plusSeconds(2)),
                "a late replay of the original enforcement must remain suppressed");
    }

    @Test
    void distinctSanctionIssuanceInSameCaseIsDeliveredWhileExactRetriesAreDeduplicated() {
        var claims = new PaperPunishmentCommitEffects.DeliveryClaims();
        var caseId = new CaseId("TESTCASE00000003");
        var target = UUID.randomUUID();
        var firstIssuedAt = Instant.parse("2026-10-10T21:00:00Z");
        var secondIssuedAt = firstIssuedAt.plusSeconds(10);
        var deliveryAt = firstIssuedAt.plusSeconds(60);

        assertTrue(claims.claim(caseId, target, firstIssuedAt, deliveryAt));
        assertFalse(claims.claim(caseId, target, firstIssuedAt, deliveryAt.plusSeconds(1)),
                "retrying the same issuance must not repeat its online effect");
        assertTrue(claims.claim(caseId, target, secondIssuedAt, deliveryAt.plusSeconds(2)),
                "a new issuance in the same case must not be blocked by the five-minute claim window");
        assertFalse(claims.claim(caseId, target, secondIssuedAt, deliveryAt.plusSeconds(3)),
                "retrying the second issuance must also be suppressed");
        assertFalse(claims.claim(caseId, target, firstIssuedAt, deliveryAt.plusSeconds(4)),
                "a late retry of the first issuance must remain suppressed");
    }

    @Test
    void delayedAndFutureNetworkEventsCannotReplayOnlineEffects() {
        var now = java.time.Instant.parse("2026-10-01T03:00:00Z");
        assertTrue(PaperPunishmentCommitEffects.recent(now, now));
        assertTrue(PaperPunishmentCommitEffects.recent(now.minusSeconds(120), now));
        assertFalse(PaperPunishmentCommitEffects.recent(now.minusSeconds(121), now));
        assertFalse(PaperPunishmentCommitEffects.recent(now.plusSeconds(31), now));
    }
    @Test
    void banTakesPrecedenceOverKickAndWarning() {
        assertEquals(
                PaperPunishmentCommitEffects.CommitEffect.BAN,
                PaperPunishmentCommitEffects.effectFor(List.of(
                        instant(SanctionType.WARNING),
                        instant(SanctionType.KICK),
                        new SanctionSpec(SanctionType.NETWORK_BAN, SanctionLength.temporary(Duration.ofDays(21)))
                ))
        );
    }

    @Test
    void kickTakesPrecedenceOverWarning() {
        assertEquals(
                PaperPunishmentCommitEffects.CommitEffect.KICK,
                PaperPunishmentCommitEffects.effectFor(List.of(
                        instant(SanctionType.WARNING),
                        instant(SanctionType.KICK)
                ))
        );
    }

    @Test
    void warningMuteAndNoOnlineEffectAreDistinguished() {
        assertEquals(
                PaperPunishmentCommitEffects.CommitEffect.WARNING,
                PaperPunishmentCommitEffects.effectFor(List.of(instant(SanctionType.WARNING)))
        );
        assertEquals(
                PaperPunishmentCommitEffects.CommitEffect.MUTE,
                PaperPunishmentCommitEffects.effectFor(List.of(
                        new SanctionSpec(SanctionType.MUTE, SanctionLength.temporary(Duration.ofHours(1)))
                ))
        );
    }

    private static SanctionSpec instant(SanctionType type) {
        return new SanctionSpec(type, SanctionLength.instant());
    }
}
