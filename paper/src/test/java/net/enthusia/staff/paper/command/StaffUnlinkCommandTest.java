package net.enthusia.staff.paper.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.enthusia.staff.domain.OperationalMode;
import net.enthusia.staff.domain.auth.AuthorizationPolicy;
import net.enthusia.staff.paper.auth.ActiveDutyAuthorizationPolicy;
import net.enthusia.staff.domain.auth.DefaultAuthorizationPolicy;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

class StaffUnlinkCommandTest {
    private static final String[] PREVIEW = { "2210b9e3-e9a3-4cfb-be20-19b8038acbf0" };
    private static final Set<String> ADMIN = Set.of(
            StaffUnlinkCommand.MANAGE_PERMISSION, "enthusiastaff.identity.admin");

    @Test
    void consoleOfflineAndMissingPermissionNeverReachRecovery() {
        List<Object> responses = new ArrayList<>();
        StaffUnlinkCommand command = fixture(new DefaultAuthorizationPolicy(), OperationalMode.ACTIVE);
        assertTrue(command.onCommand(fake(CommandSender.class, true, ADMIN, responses), null, StaffUnlinkCommand.NAME, PREVIEW));
        assertTrue(command.onCommand(fake(Player.class, false, ADMIN, responses), null, StaffUnlinkCommand.NAME, PREVIEW));
        Set<String> adminWithoutGrant = Set.of("enthusiastaff.identity.admin");
        assertTrue(command.onCommand(fake(Player.class, true, adminWithoutGrant, responses), null, StaffUnlinkCommand.NAME, PREVIEW));
        assertEquals(3, responses.size());
    }

    @Test
    void offDutyNonAdminAndReadOnlyModeNeverReachRecovery() {
        List<Object> responses = new ArrayList<>();
        var offDuty = new ActiveDutyAuthorizationPolicy(new DefaultAuthorizationPolicy(), ignored -> false);
        assertTrue(fixture(offDuty, OperationalMode.ACTIVE).onCommand(
                fake(Player.class, true, ADMIN, responses), null, StaffUnlinkCommand.NAME, PREVIEW));
        Set<String> modWithGrant = Set.of(StaffUnlinkCommand.MANAGE_PERMISSION, "enthusiastaff.identity.mod");
        assertTrue(fixture(new DefaultAuthorizationPolicy(), OperationalMode.ACTIVE).onCommand(
                fake(Player.class, true, modWithGrant, responses), null, StaffUnlinkCommand.NAME, PREVIEW));
        assertTrue(fixture(new DefaultAuthorizationPolicy(), OperationalMode.READ_ONLY_FAILURE).onCommand(
                fake(Player.class, true, ADMIN, responses), null, StaffUnlinkCommand.NAME, PREVIEW));
        assertEquals(3, responses.size());
    }

    @Test
    void targetAndReferenceRequireFullUuids() {
        assertEquals(UUID.fromString(PREVIEW[0]), StaffUnlinkCommand.exactUuid(PREVIEW[0]));
        assertNull(StaffUnlinkCommand.exactUuid("1-1-1-1-1"));
        assertNull(StaffUnlinkCommand.exactUuid("a".repeat(36)));
    }

    private static StaffUnlinkCommand fixture(AuthorizationPolicy authorization, OperationalMode mode) {
        return new StaffUnlinkCommand(null, Clock.systemUTC(), () -> OperationalMode.ACTIVE, () -> mode,
                authorization, ignored -> true, () -> fail("Recovery must not be reached"), null);
    }

    private static <T> T fake(Class<T> type, boolean online, Set<String> permissions, List<Object> responses) {
        UUID id = UUID.randomUUID();
        return type.cast(Proxy.newProxyInstance(Thread.currentThread().getContextClassLoader(), new Class<?>[] { type },
                (proxy, method, args) -> switch (method.getName()) {
                    case "isOnline" -> online;
                    case "hasPermission" -> permissions.contains(args[0]);
                    case "getUniqueId" -> id;
                    case "getName" -> "FixtureStaff";
                    case "sendMessage" -> {
                        responses.add(args[0]);
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                }));
    }
}
