package net.enthusia.staff.paper.account;

import java.util.Optional;
import java.util.UUID;
import net.enthusia.staff.domain.application.AccountLinkRecoveryService;
import net.enthusia.staff.domain.application.DiscordSrvMigrationService.MirrorResult;
import net.enthusia.staff.domain.auth.Actor;
import net.enthusia.staff.domain.ports.DiscordModerationPersistenceStore;
import net.enthusia.staff.domain.ports.DiscordModerationPersistenceStore.VersionedLink;

/** Separates staff recovery from the public self-service unlink flow. */
public final class PaperStaffAccountLinkRecovery {
    private final AccountLinkRecoveryService recovery;
    private final DiscordModerationPersistenceStore identities;
    private final PaperAccountLinkRuntime legacy;

    public PaperStaffAccountLinkRecovery(
            AccountLinkRecoveryService recovery,
            DiscordModerationPersistenceStore identities,
            PaperAccountLinkRuntime legacy
    ) {
        this.recovery = recovery;
        this.identities = identities;
        this.legacy = legacy;
    }

    public Optional<VersionedLink> currentLink(UUID target) {
        return identities.currentLink(target);
    }

    public Result unlink(Actor actor, VersionedLink expected, String operationKey) {
        var link = expected.link();
        boolean changed = recovery.forceUnlink(
                actor, link.discordUserId(), link.minecraftPlayerId(),
                expected.linkId(), expected.revision(), operationKey
        );
        if (!changed) {
            return new Result(false, MirrorResult.UNCHANGED);
        }
        // Authoritative recovery already committed. Never represent a mirror exception as a rollback.
        try {
            return new Result(true, legacy.sync(link.discordUserId()));
        } catch (RuntimeException unavailable) {
            return new Result(true, MirrorResult.UNAVAILABLE);
        }
    }

    public record Result(boolean changed, MirrorResult mirror) {
    }
}
