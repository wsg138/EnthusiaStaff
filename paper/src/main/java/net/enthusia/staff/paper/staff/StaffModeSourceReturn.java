package net.enthusia.staff.paper.staff;

import java.lang.ref.WeakReference;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import net.enthusia.staff.domain.staff.StaffSessionSnapshot;
import net.enthusia.staff.domain.staff.StaffSessionState;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/** Local evidence of the exact source restoration. A reconnect or process restart invalidates it. */
final class StaffModeSourceReturn {
    private static final long RECEIPT_SECONDS = 60L;
    private final WeakReference<Player> connection;
    private final StaffSessionSnapshot source;
    private final UUID transferId;
    private final Instant expiresAt;
    private final ItemStack[] inventory;
    private final int level;
    private final int totalExperience;
    private final float experience;

    // Called on the source entity only after verifying restoration against the durable snapshot.
    StaffModeSourceReturn(Player player, StaffSessionSnapshot source, UUID transferId, Instant now) {
        this.connection = new WeakReference<>(player);
        this.source = source;
        this.transferId = transferId;
        this.expiresAt = now.plusSeconds(RECEIPT_SECONDS);
        this.inventory = player.getInventory().getContents().clone();
        Arrays.setAll(inventory, slot -> inventory[slot] == null ? null : inventory[slot].clone());
        this.level = player.getLevel();
        this.totalExperience = player.getTotalExperience();
        this.experience = player.getExp();
    }

    StaffSessionSnapshot source() {
        return source;
    }

    boolean validAt(Instant now) {
        return expiresAt.isAfter(now);
    }

    boolean matches(UUID playerId, UUID sessionId, long detachedRevision, UUID transfer, String serverId) {
        return source.staffId().equals(playerId)
                && source.sessionId().equals(sessionId)
                && source.revision() + 1 == detachedRevision
                && source.state() == StaffSessionState.ACTIVE
                && source.serverId().equals(serverId)
                && transferId.equals(transfer);
    }

    boolean ownsReturn(StaffSessionSnapshot returned) {
        return returned != null && returned.state() == StaffSessionState.ACTIVE
                && source.staffId().equals(returned.staffId()) && source.sessionId().equals(returned.sessionId())
                && source.serverId().equals(returned.serverId()) && returned.revision() == source.revision() + 2
                && samePayload(returned);
    }

    private boolean samePayload(StaffSessionSnapshot returned) {
        return source.schemaVersion() == returned.schemaVersion()
                && source.checksum().equals(returned.checksum())
                && Arrays.equals(source.snapshot(), returned.snapshot());
    }

    boolean stillHere(Player player, Instant now) {
        return validAt(now) && connection.refersTo(player) && player.isOnline() && !player.isDead()
                && source.staffId().equals(player.getUniqueId());
    }

    /** Movement and ticking timers are expected; never clear changed possessions or experience. */
    boolean holdsRestoredInventory(Player player) {
        ItemStack cursor = player.getItemOnCursor();
        return (cursor == null || cursor.getType().isAir())
                && Arrays.equals(inventory, player.getInventory().getContents())
                && level == player.getLevel() && totalExperience == player.getTotalExperience()
                && Float.compare(experience, player.getExp()) == 0;
    }
}
