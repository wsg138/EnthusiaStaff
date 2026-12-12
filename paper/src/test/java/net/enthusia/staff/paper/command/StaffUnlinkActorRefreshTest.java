package net.enthusia.staff.paper.command;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.fail;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import net.enthusia.staff.domain.auth.Actor;
import net.enthusia.staff.domain.auth.StaffRank;
import org.junit.jupiter.api.Test;

class StaffUnlinkActorRefreshTest {
    private static final Actor ACTOR = new Actor(UUID.randomUUID(), "FixtureStaff", StaffRank.ADMIN);

    @Test
    void usableAuthorityComesOnlyFromEntityCallback() {
        assertSame(ACTOR, StaffUnlinkActorRefresh.await((refresh, retired) -> {
            refresh.run();
            return true;
        }, () -> ACTOR, Duration.ZERO));
        assertNull(StaffUnlinkActorRefresh.await((refresh, retired) -> {
            refresh.run();
            return true;
        }, () -> null, Duration.ZERO));
    }

    @Test
    void rejectedOrRetiredEntityNeverResolvesPermissions() {
        assertNull(StaffUnlinkActorRefresh.await((refresh, retired) -> false,
                () -> fail("Rejected entity must not resolve permissions"), Duration.ZERO));
        assertNull(StaffUnlinkActorRefresh.await((refresh, retired) -> {
            retired.run();
            refresh.run();
            return true;
        }, () -> fail("Retired entity must not resolve permissions"), Duration.ZERO));
    }

    @Test
    void timeoutInvalidatesLateCallbackAndResolutionFailureDenies() {
        AtomicReference<Runnable> late = new AtomicReference<>();
        assertNull(StaffUnlinkActorRefresh.await((refresh, retired) -> {
            late.set(refresh);
            return true;
        }, () -> fail("Late entity must not resolve permissions"), Duration.ZERO));
        late.get().run();
        assertNull(StaffUnlinkActorRefresh.await((refresh, retired) -> {
            refresh.run();
            return true;
        }, () -> { throw new IllegalStateException("fixture scheduler failure"); }, Duration.ZERO));
    }
}
