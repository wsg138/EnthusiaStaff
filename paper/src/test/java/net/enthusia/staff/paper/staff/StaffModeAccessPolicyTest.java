package net.enthusia.staff.paper.staff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.enthusia.staff.domain.auth.StaffRank;
import org.bukkit.GameMode;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.junit.jupiter.api.Test;

class StaffModeAccessPolicyTest {
    @Test
    void helperCannotMoveItemsOrUseAdvancedTools() {
        assertTrue(StaffModeAccessPolicy.blocksAllInventoryMutation(StaffRank.HELPER));
        assertTrue(StaffModeAccessPolicy.blocksInventoryMutation(StaffRank.HELPER, false));
        assertTrue(StaffModeAccessPolicy.blocksInventoryMutation(StaffRank.HELPER, true));
        assertTrue(StaffModeAccessPolicy.blocksEnderChestOpen(StaffRank.HELPER));
        assertTrue(StaffModeAccessPolicy.blocksEnderChestMutation(StaffRank.HELPER));
        assertFalse(StaffModeAccessPolicy.hasAdvancedStaffTools(StaffRank.HELPER));
        assertEquals(GameMode.SURVIVAL, StaffModeAccessPolicy.initialGameMode(StaffRank.HELPER));
        // Helpers choose between Survival and Spectator while on duty.
        assertTrue(StaffModeAccessPolicy.allowsGameMode(StaffRank.HELPER, GameMode.SURVIVAL));
        assertTrue(StaffModeAccessPolicy.allowsGameMode(StaffRank.HELPER, GameMode.SPECTATOR));
        assertFalse(StaffModeAccessPolicy.allowsGameMode(StaffRank.HELPER, GameMode.CREATIVE));
        assertFalse(StaffModeAccessPolicy.allowsGameMode(StaffRank.HELPER, GameMode.ADVENTURE));
    }

    @Test
    void creativeItemGainAllowedForAdminAndAboveOnly() {
        // Lincoln's policy (Dec 18, 2026), revised from the original blanket block:
        // Admin and above (the creative-on-duty ranks: Developer, Admin, Founder)
        // keep creative gains in staff mode; everyone below is denied. Gained items
        // are tagged staff-creative and contained separately. Unrestricted
        // identities bypass the rank gate.
        for (StaffRank rank : new StaffRank[] {
                StaffRank.DEVELOPER, StaffRank.ADMIN, StaffRank.FOUNDER}) {
            assertTrue(StaffModeAccessPolicy.allowsCreativeItemGain(rank),
                    "expected creative gain allowed for " + rank);
            assertFalse(StaffModeAccessPolicy.blocksCreativeItemGain(rank, false),
                    "expected creative gain not blocked for " + rank);
        }
        for (StaffRank rank : new StaffRank[] {
                StaffRank.HELPER, StaffRank.MOD, StaffRank.SYSTEM}) {
            assertFalse(StaffModeAccessPolicy.allowsCreativeItemGain(rank),
                    "expected creative gain not allowed for " + rank);
            assertTrue(StaffModeAccessPolicy.blocksCreativeItemGain(rank, false),
                    "expected creative gain blocked for " + rank);
        }
        assertFalse(StaffModeAccessPolicy.allowsCreativeItemGain(null));
        assertTrue(StaffModeAccessPolicy.blocksCreativeItemGain(null, false));
        for (StaffRank rank : StaffRank.values()) {
            assertFalse(StaffModeAccessPolicy.blocksCreativeItemGain(rank, true),
                    "expected creative gain allowed for unrestricted " + rank);
        }
        assertFalse(StaffModeAccessPolicy.blocksCreativeItemGain(null, true));
    }

    @Test
    void selfDropPickupAllowedForAdminAndAboveOnly() {
        // Lincoln's policy: while on duty, Admin and above may pick up only items
        // they dropped themselves. The gate names the same rank set as creative
        // gains; ranks below keep the pre-existing inventory-move policy.
        for (StaffRank rank : new StaffRank[] {
                StaffRank.DEVELOPER, StaffRank.ADMIN, StaffRank.FOUNDER}) {
            assertTrue(StaffModeAccessPolicy.allowsSelfDropPickup(rank),
                    "expected self-drop pickup allowed for " + rank);
        }
        for (StaffRank rank : new StaffRank[] {
                StaffRank.HELPER, StaffRank.MOD, StaffRank.SYSTEM}) {
            assertFalse(StaffModeAccessPolicy.allowsSelfDropPickup(rank),
                    "expected self-drop pickup gate closed for " + rank);
        }
        assertFalse(StaffModeAccessPolicy.allowsSelfDropPickup(null));
    }

    @Test
    void staffCreativeContainerDepositClassification() {
        // Placing or swapping a staff-creative stack into a container slot is a deposit.
        assertTrue(StaffModeAccessPolicy.blocksStaffCreativeContainerDeposit(
                InventoryAction.PLACE_ALL, true, true, false));
        assertTrue(StaffModeAccessPolicy.blocksStaffCreativeContainerDeposit(
                InventoryAction.PLACE_ONE, true, true, false));
        assertTrue(StaffModeAccessPolicy.blocksStaffCreativeContainerDeposit(
                InventoryAction.SWAP_WITH_CURSOR, true, true, false));
        assertTrue(StaffModeAccessPolicy.blocksStaffCreativeContainerDeposit(
                InventoryAction.HOTBAR_SWAP, true, true, false));
        // Shift-clicking a staff-creative stack out of the player inventory moves
        // it into the open container: also a deposit.
        assertTrue(StaffModeAccessPolicy.blocksStaffCreativeContainerDeposit(
                InventoryAction.MOVE_TO_OTHER_INVENTORY, false, false, true));
        // Untagged stacks are never deposits under this rule.
        assertFalse(StaffModeAccessPolicy.blocksStaffCreativeContainerDeposit(
                InventoryAction.PLACE_ALL, true, false, false));
        assertFalse(StaffModeAccessPolicy.blocksStaffCreativeContainerDeposit(
                InventoryAction.MOVE_TO_OTHER_INVENTORY, false, false, false));
        // Taking a stack out of a container, or moving one within the player
        // inventory, is not a deposit.
        assertFalse(StaffModeAccessPolicy.blocksStaffCreativeContainerDeposit(
                InventoryAction.MOVE_TO_OTHER_INVENTORY, true, false, true));
        assertFalse(StaffModeAccessPolicy.blocksStaffCreativeContainerDeposit(
                InventoryAction.PICKUP_ALL, true, true, false));
        assertFalse(StaffModeAccessPolicy.blocksStaffCreativeContainerDeposit(
                InventoryAction.PLACE_ALL, false, true, false));
        assertFalse(StaffModeAccessPolicy.blocksStaffCreativeContainerDeposit(
                null, true, true, true));
    }

    @Test
    void deniedGameModeAuditRecordsOnlyRequestedMode() {
        assertEquals("requested=CREATIVE",
                StaffModeManager.deniedGameModeAuditDetail(GameMode.CREATIVE));
        assertEquals("requested=ADVENTURE",
                StaffModeManager.deniedGameModeAuditDetail(GameMode.ADVENTURE));
        assertFalse(StaffModeAccessPolicy.allowsGameMode(StaffRank.HELPER, GameMode.CREATIVE));
        assertTrue(StaffModeAccessPolicy.allowsGameMode(StaffRank.HELPER, GameMode.SPECTATOR));
    }

    @Test
    void developerKeepsSeparateModerationAuthorityButUnrestrictedTechnicalStaffMode() {
        assertFalse(StaffRank.DEVELOPER.canApprovePunishmentRequests());
        assertFalse(StaffModeAccessPolicy.blocksInventoryMutation(StaffRank.DEVELOPER, false));
        assertFalse(StaffModeAccessPolicy.blocksInventoryMutation(StaffRank.DEVELOPER, true));
        assertFalse(StaffModeAccessPolicy.blocksEnderChestOpen(StaffRank.DEVELOPER));
        assertFalse(StaffModeAccessPolicy.blocksEnderChestMutation(StaffRank.DEVELOPER));
        assertTrue(StaffModeAccessPolicy.hasAdvancedStaffTools(StaffRank.DEVELOPER));
        assertEquals(GameMode.CREATIVE, StaffModeAccessPolicy.initialGameMode(StaffRank.DEVELOPER));
        for (GameMode gameMode : GameMode.values()) {
            assertTrue(StaffModeAccessPolicy.allowsGameMode(StaffRank.DEVELOPER, gameMode));
        }
    }

    @Test
    void onlyDeveloperGetsCombatTestingExceptionWithoutModerationAuthority() {
        assertTrue(StaffModeAccessPolicy.allowsCombatTesting(StaffRank.DEVELOPER));
        assertFalse(StaffModeAccessPolicy.allowsCombatTesting(StaffRank.HELPER));
        assertFalse(StaffModeAccessPolicy.allowsCombatTesting(StaffRank.MOD));
        assertFalse(StaffModeAccessPolicy.allowsCombatTesting(StaffRank.ADMIN));
        assertFalse(StaffModeAccessPolicy.allowsCombatTesting(StaffRank.FOUNDER));
        assertFalse(StaffRank.DEVELOPER.canApprovePunishmentRequests());
    }

    @Test
    void modCannotOpenOrMutateEnderChestInStaffMode() {
        assertFalse(StaffModeAccessPolicy.blocksInventoryMutation(StaffRank.MOD, false));
        assertTrue(StaffModeAccessPolicy.blocksInventoryMutation(StaffRank.MOD, true));
        assertTrue(StaffModeAccessPolicy.blocksEnderChestOpen(StaffRank.MOD));
        assertTrue(StaffModeAccessPolicy.blocksEnderChestMutation(StaffRank.MOD));
        // Mods start in protected Survival but may switch to real Spectator.
        assertEquals(GameMode.SURVIVAL, StaffModeAccessPolicy.initialGameMode(StaffRank.MOD));
        assertTrue(StaffModeAccessPolicy.allowsGameMode(StaffRank.MOD, GameMode.SURVIVAL));
        assertTrue(StaffModeAccessPolicy.allowsGameMode(StaffRank.MOD, GameMode.SPECTATOR));
        assertFalse(StaffModeAccessPolicy.allowsGameMode(StaffRank.MOD, GameMode.CREATIVE));
    }

    @Test
    void adminEnderChestIsViewOnlyAndFounderRetainsOwnerAccess() {
        assertFalse(StaffModeAccessPolicy.blocksAllInventoryMutation(StaffRank.ADMIN));
        assertFalse(StaffModeAccessPolicy.blocksInventoryMutation(StaffRank.ADMIN, false));
        assertTrue(StaffModeAccessPolicy.blocksInventoryMutation(StaffRank.ADMIN, true));
        assertFalse(StaffModeAccessPolicy.blocksEnderChestOpen(StaffRank.ADMIN));
        assertTrue(StaffModeAccessPolicy.blocksEnderChestMutation(StaffRank.ADMIN));
        assertEquals(GameMode.CREATIVE, StaffModeAccessPolicy.initialGameMode(StaffRank.ADMIN));

        assertFalse(StaffModeAccessPolicy.blocksAllInventoryMutation(StaffRank.FOUNDER));
        assertFalse(StaffModeAccessPolicy.blocksInventoryMutation(StaffRank.FOUNDER, false));
        assertFalse(StaffModeAccessPolicy.blocksInventoryMutation(StaffRank.FOUNDER, true));
        assertFalse(StaffModeAccessPolicy.blocksEnderChestOpen(StaffRank.FOUNDER));
        assertFalse(StaffModeAccessPolicy.blocksEnderChestMutation(StaffRank.FOUNDER));
        assertEquals(GameMode.CREATIVE, StaffModeAccessPolicy.initialGameMode(StaffRank.FOUNDER));
    }

    @Test
    void adminAndFounderCanSelectAnyVanillaGameMode() {
        for (StaffRank rank : new StaffRank[]{StaffRank.ADMIN, StaffRank.FOUNDER}) {
            for (GameMode gameMode : GameMode.values()) {
                assertTrue(StaffModeAccessPolicy.allowsGameMode(rank, gameMode));
            }
        }
    }

    @Test
    void helperChoosesBetweenSurvivalAndSpectator() {
        assertTrue(StaffModeAccessPolicy.allowsGameMode(StaffRank.HELPER, GameMode.SURVIVAL));
        assertTrue(StaffModeAccessPolicy.allowsGameMode(StaffRank.HELPER, GameMode.SPECTATOR));
        assertFalse(StaffModeAccessPolicy.allowsGameMode(StaffRank.HELPER, GameMode.CREATIVE));
        assertFalse(StaffModeAccessPolicy.allowsGameMode(StaffRank.HELPER, GameMode.ADVENTURE));
    }

    @Test
    void modChoosesBetweenProtectedSurvivalAndSpectator() {
        assertTrue(StaffModeAccessPolicy.allowsGameMode(StaffRank.MOD, GameMode.SURVIVAL));
        assertTrue(StaffModeAccessPolicy.allowsGameMode(StaffRank.MOD, GameMode.SPECTATOR));
        assertFalse(StaffModeAccessPolicy.allowsGameMode(StaffRank.MOD, GameMode.CREATIVE));
        assertFalse(StaffModeAccessPolicy.allowsGameMode(StaffRank.MOD, GameMode.ADVENTURE));
    }

    @Test
    void rankReconciliationPreservesAllowedModesAndOnlyCorrectsDisallowedOnes() {
        assertEquals(
                GameMode.SURVIVAL,
                StaffModeAccessPolicy.reconciledGameMode(StaffRank.ADMIN, GameMode.SURVIVAL)
        );
        assertEquals(
                GameMode.SPECTATOR,
                StaffModeAccessPolicy.reconciledGameMode(StaffRank.FOUNDER, GameMode.SPECTATOR)
        );
        assertEquals(
                GameMode.SURVIVAL,
                StaffModeAccessPolicy.reconciledGameMode(StaffRank.MOD, GameMode.CREATIVE)
        );
        assertEquals(
                GameMode.SPECTATOR,
                StaffModeAccessPolicy.reconciledGameMode(StaffRank.MOD, GameMode.SPECTATOR)
        );
    }

    @Test
    void currentItemAndCursorStaffToolsAlwaysBlockInventoryTransfer() {
        for (ClickType click : ClickType.values()) {
            assertTrue(StaffModeAccessPolicy.blocksStaffToolTransfer(click, true, false, false, false));
            assertTrue(StaffModeAccessPolicy.blocksStaffToolTransfer(click, false, true, false, false));
        }
    }

    @Test
    void numberKeyBlocksOnlyWhenReferencedHotbarItemIsStaffTool() {
        assertTrue(StaffModeAccessPolicy.blocksStaffToolTransfer(
                ClickType.NUMBER_KEY, false, false, true, false));
        assertFalse(StaffModeAccessPolicy.blocksStaffToolTransfer(
                ClickType.NUMBER_KEY, false, false, false, true));
        assertFalse(StaffModeAccessPolicy.blocksStaffToolTransfer(
                ClickType.NUMBER_KEY, false, false, false, false));
    }

    @Test
    void inventoryOffhandSwapBlocksOnlyWhenOffhandItemIsStaffTool() {
        assertTrue(StaffModeAccessPolicy.blocksStaffToolTransfer(
                ClickType.SWAP_OFFHAND, false, false, false, true));
        assertFalse(StaffModeAccessPolicy.blocksStaffToolTransfer(
                ClickType.SWAP_OFFHAND, false, false, true, false));
        assertFalse(StaffModeAccessPolicy.blocksStaffToolTransfer(
                ClickType.SWAP_OFFHAND, false, false, false, false));
    }

    @Test
    void unrelatedClickDoesNotBlockBecauseUnreferencedHotbarOrOffhandContainsStaffTool() {
        assertFalse(StaffModeAccessPolicy.blocksStaffToolTransfer(
                ClickType.LEFT, false, false, true, true));
    }

    @Test
    void systemRankDoesNotReceivePlayerInventoryOrEnderAccess() {
        assertTrue(StaffModeAccessPolicy.blocksAllInventoryMutation(StaffRank.SYSTEM));
        assertTrue(StaffModeAccessPolicy.blocksInventoryMutation(StaffRank.SYSTEM, false));
        assertTrue(StaffModeAccessPolicy.blocksEnderChestOpen(StaffRank.SYSTEM));
        assertTrue(StaffModeAccessPolicy.blocksEnderChestMutation(StaffRank.SYSTEM));
        assertTrue(StaffModeAccessPolicy.blocksInventoryMutation(StaffRank.SYSTEM, true));
        assertFalse(StaffModeAccessPolicy.hasAdvancedStaffTools(StaffRank.SYSTEM));
    }

    @Test
    void unresolvedRankFailsClosedForInventoryAndEnderAccess() {
        assertTrue(StaffModeAccessPolicy.blocksAllInventoryMutation(null));
        assertTrue(StaffModeAccessPolicy.blocksInventoryMutation(null, false));
        assertTrue(StaffModeAccessPolicy.blocksEnderChestOpen(null));
        assertTrue(StaffModeAccessPolicy.blocksEnderChestMutation(null));
        assertTrue(StaffModeAccessPolicy.blocksInventoryMutation(null, true));
        assertFalse(StaffModeAccessPolicy.hasAdvancedStaffTools(null));
    }
}
