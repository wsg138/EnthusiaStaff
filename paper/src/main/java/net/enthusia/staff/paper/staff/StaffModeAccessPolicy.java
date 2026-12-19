package net.enthusia.staff.paper.staff;

import java.util.Objects;
import net.enthusia.staff.domain.auth.StaffRank;
import org.bukkit.GameMode;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;

public final class StaffModeAccessPolicy {
    private StaffModeAccessPolicy() {
    }

    static boolean blocksAllInventoryMutation(StaffRank rank) {
        return rank == null || rank == StaffRank.HELPER || rank == StaffRank.SYSTEM;
    }

    static boolean blocksEnderChestOpen(StaffRank rank) {
        return rank != StaffRank.DEVELOPER && rank != StaffRank.ADMIN && rank != StaffRank.FOUNDER;
    }

    static boolean blocksEnderChestMutation(StaffRank rank) {
        return rank != StaffRank.DEVELOPER && rank != StaffRank.FOUNDER;
    }

    static boolean blocksInventoryMutation(StaffRank rank, boolean enderChestView) {
        return blocksAllInventoryMutation(rank)
                || (enderChestView && blocksEnderChestMutation(rank));
    }

    /**
     * The ranks Lincoln's creative policy names as "Admin and above": the same ranks
     * that are creative on duty (see {@link #initialGameMode}). Developer is the
     * technical testing rank and is grouped with Admin/Founder everywhere creative
     * access is decided in this policy, so it is included; Helper, Mod, System and
     * unknown ranks are not.
     */
    static boolean allowsCreativeItemGain(StaffRank rank) {
        return rank == StaffRank.DEVELOPER || rank == StaffRank.ADMIN || rank == StaffRank.FOUNDER;
    }

    /**
     * Creative-menu gains on duty (Lincoln's policy, Dec 18, 2026): Admin and above
     * keep creative and may take items from the creative menu and use them, so gains
     * are blocked only below that set. Gained items are tagged as staff-creative
     * items by the caller and contained by the container/drop/pickup rules; only
     * explicitly unrestricted identities bypass the rank gate entirely.
     */
    static boolean blocksCreativeItemGain(StaffRank rank, boolean unrestricted) {
        return !unrestricted && !allowsCreativeItemGain(rank);
    }

    /**
     * Whether an on-duty player of this rank may pick up an item entity they dropped
     * themselves (Lincoln's policy, Dec 18, 2026): Admin and above only. Items dropped
     * by other players and natural drops stay refused at those ranks; ranks below
     * keep whatever the pre-existing inventory-move policy already gave them.
     */
    static boolean allowsSelfDropPickup(StaffRank rank) {
        return allowsCreativeItemGain(rank);
    }

    /**
     * Whether a click would deposit the involved stack into the open top (container)
     * inventory. {@code incomingIsStaffCreative} describes the stack that would enter
     * the container (the cursor, or the hotbar/offhand stack a number-key or
     * swap-offhand click references); {@code currentIsStaffCreative} describes the
     * clicked slot's current stack. A staff-creative stack must never enter a
     * container, so both the direct placement into a top slot and the shift-click
     * transfer out of the player inventory are deposits.
     */
    static boolean blocksStaffCreativeContainerDeposit(
            InventoryAction action, boolean clickedTopInventory,
            boolean incomingIsStaffCreative, boolean currentIsStaffCreative) {
        if (action == null) {
            return false;
        }
        if (clickedTopInventory) {
            return incomingIsStaffCreative && switch (action) {
                case PLACE_ALL, PLACE_SOME, PLACE_ONE, SWAP_WITH_CURSOR,
                        HOTBAR_SWAP, HOTBAR_MOVE_AND_READD -> true;
                default -> false;
            };
        }
        return currentIsStaffCreative && action == InventoryAction.MOVE_TO_OTHER_INVENTORY;
    }

    static boolean blocksStaffToolTransfer(
            ClickType click,
            boolean currentItemIsStaffTool,
            boolean cursorIsStaffTool,
            boolean referencedHotbarItemIsStaffTool,
            boolean offhandItemIsStaffTool
    ) {
        Objects.requireNonNull(click, "click");
        if (currentItemIsStaffTool || cursorIsStaffTool) {
            return true;
        }
        return switch (click) {
            case NUMBER_KEY -> referencedHotbarItemIsStaffTool;
            case SWAP_OFFHAND -> offhandItemIsStaffTool;
            default -> false;
        };
    }

    public static GameMode initialGameMode(StaffRank rank) {
        if (rank == StaffRank.DEVELOPER || rank == StaffRank.ADMIN || rank == StaffRank.FOUNDER) {
            return GameMode.CREATIVE;
        }
        if (rank == StaffRank.HELPER || rank == StaffRank.MOD) {
            return GameMode.SURVIVAL;
        }
        return GameMode.SPECTATOR;
    }

    public static boolean allowsGameMode(StaffRank rank, GameMode gameMode) {
        Objects.requireNonNull(gameMode, "gameMode");
        if (rank == StaffRank.DEVELOPER || rank == StaffRank.ADMIN || rank == StaffRank.FOUNDER) {
            // Technical Developer and administrative ranks have unrestricted real game-mode choice.
            return true;
        }
        if (rank == StaffRank.HELPER || rank == StaffRank.MOD) {
            return gameMode == GameMode.SURVIVAL || gameMode == GameMode.SPECTATOR;
        }
        // SYSTEM and any other non-player rank keep the historical spectator-only grant.
        return rank == StaffRank.SYSTEM && gameMode == GameMode.SPECTATOR;
    }

    static boolean allowsCombatTesting(StaffRank rank) {
        return rank == StaffRank.DEVELOPER;
    }

    static GameMode reconciledGameMode(StaffRank rank, GameMode currentGameMode) {
        Objects.requireNonNull(currentGameMode, "currentGameMode");
        return allowsGameMode(rank, currentGameMode)
                ? currentGameMode
                : initialGameMode(rank);
    }

    static boolean hasAdvancedStaffTools(StaffRank rank) {
        return rank != null && rank != StaffRank.HELPER && rank != StaffRank.SYSTEM;
    }
}
