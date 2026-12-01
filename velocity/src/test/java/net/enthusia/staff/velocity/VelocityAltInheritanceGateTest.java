package net.enthusia.staff.velocity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.spec.SecretKeySpec;
import net.enthusia.staff.common.security.HmacTokenService;
import net.enthusia.staff.common.security.NetworkIdentityProtector;
import net.enthusia.staff.domain.OperationalMode;
import net.enthusia.staff.domain.alt.NetworkIdentityObservationResult;
import net.enthusia.staff.domain.ports.NetworkIdentityStore;
import net.enthusia.staff.domain.ports.PlayerDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

class VelocityAltInheritanceGateTest {
    private static final UUID PLAYER_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final String CONNECTED = "observeConnectedAlts";
    private static final String ADDRESS = "observeAndInherit";
    private static final String SEEN = "recordSeen";
    private static final String FLAG = "alt-inheritance.enabled=";
    private static final String QUEUE = "queueOnlineAltReconciliation";
    private static final MethodHandles.Lookup LOOKUP = privateLookup();

    @TempDir
    Path directory;

    @Test
    void disabledLoginRecordsPresenceWithoutInheritance() throws Throwable {
        var fixture = fixture(false);
        login(fixture, OperationalMode.ACTIVE);
        assertEquals(List.of(SEEN), fixture.calls());
    }

    @Test
    void enabledLoginObservesBothSourcesButSuppressesInactiveAuthority() throws Throwable {
        var fixture = fixture(true);
        login(fixture, OperationalMode.ACTIVE);
        assertEquals(List.of(SEEN, CONNECTED + ":false", ADDRESS + ":false"), fixture.calls());
        fixture.calls().clear();
        login(fixture, OperationalMode.SHADOW_MIGRATION);
        assertEquals(List.of(SEEN, CONNECTED + ":true", ADDRESS + ":true"), fixture.calls());
    }

    @Test
    void periodicQueueAndWorkerRejectDisabledInheritance() throws Throwable {
        var fixture = fixture(false);
        try (ExecutorService workers = Executors.newSingleThreadExecutor()) {
            set(fixture.plugin(), "workers", ExecutorService.class, workers);
            setMode(fixture.plugin(), OperationalMode.ACTIVE);
            invoke(fixture.plugin(), QUEUE);
            drain(workers);
            invoke(fixture.plugin(), "reconcileOnlineAlts");
            assertTrue(fixture.calls().isEmpty());
        }
    }

    @Test
    void enabledPeriodicQueueReconcilesOnlyUnderActiveAuthority() throws Throwable {
        var fixture = fixture(true);
        try (ExecutorService workers = Executors.newSingleThreadExecutor()) {
            set(fixture.plugin(), "workers", ExecutorService.class, workers);
            setMode(fixture.plugin(), OperationalMode.SHADOW_MIGRATION);
            invoke(fixture.plugin(), QUEUE);
            drain(workers);
            assertTrue(fixture.calls().isEmpty());
            setMode(fixture.plugin(), OperationalMode.ACTIVE);
            invoke(fixture.plugin(), QUEUE);
            drain(workers);
            assertEquals(List.of(CONNECTED + ":false"), fixture.calls());
        }
    }

    private Fixture fixture(boolean enabled) throws ReflectiveOperationException, java.io.IOException {
        var calls = new ArrayList<String>();
        Player player = proxy(Player.class, (self, method, args) -> switch (method.getName()) {
            case "getUniqueId" -> PLAYER_ID;
            case "getUsername" -> "TestPlayer";
            case "getRemoteAddress" -> new InetSocketAddress("127.0.0.1", 25565);
            default -> throw new AssertionError(method.getName());
        });
        ProxyServer server = proxy(ProxyServer.class, (self, method, args) -> {
            if ("getAllPlayers".equals(method.getName())) {
                return List.of(player);
            }
            throw new AssertionError(method.getName());
        });
        var plugin = new EnthusiaStaffVelocityPlugin(server, LoggerFactory.getLogger(getClass()), directory);
        set(plugin, "configuration", VelocityConfiguration.class, config(enabled));
        set(plugin, "playerDirectory", PlayerDirectory.class, proxy(PlayerDirectory.class, (self, method, args) -> {
            assertEquals(SEEN, method.getName());
            assertEquals(PLAYER_ID, args[0]);
            calls.add(method.getName());
            return null;
        }));
        set(plugin, "networkIdentityStore", NetworkIdentityStore.class, proxy(
                NetworkIdentityStore.class, (self, method, args) -> {
                    assertTrue(List.of(CONNECTED, ADDRESS).contains(method.getName()));
                    assertEquals(PLAYER_ID, args[0]);
                    boolean suppressed = (boolean) args[args.length - 1];
                    calls.add(method.getName() + ":" + suppressed);
                    return new NetworkIdentityObservationResult(0, 0, 0, suppressed);
                }));
        set(plugin, "networkIdentityProtector", NetworkIdentityProtector.class, protector());
        return new Fixture(plugin, player, calls);
    }

    private VelocityConfiguration config(boolean enabled) throws java.io.IOException {
        VelocityConfiguration.load(directory);
        Path file = directory.resolve("config.properties");
        String original = Files.readString(file);
        assertTrue(original.contains(FLAG + "false"));
        Files.writeString(file, original.replace(FLAG + "false", FLAG + enabled));
        return VelocityConfiguration.load(directory);
    }

    private static NetworkIdentityProtector protector() {
        var random = new SecureRandom();
        byte[] hmac = new byte[32];
        byte[] aes = new byte[32];
        random.nextBytes(hmac);
        random.nextBytes(aes);
        return new NetworkIdentityProtector(
                new HmacTokenService(1, new SecretKeySpec(hmac, "HmacSHA256")),
                1, new SecretKeySpec(aes, "AES"), random);
    }

    private static void drain(ExecutorService workers) throws Exception {
        workers.submit(() -> { }).get(5, TimeUnit.SECONDS);
    }

    private static void login(Fixture fixture, OperationalMode mode) throws Throwable {
        LOOKUP.findVirtual(EnthusiaStaffVelocityPlugin.class, "recordPlayerAndNetworkIdentity",
                MethodType.methodType(void.class, LoginEvent.class, OperationalMode.class))
                .invoke(fixture.plugin(), new LoginEvent(fixture.player()), mode);
    }

    private static void invoke(EnthusiaStaffVelocityPlugin plugin, String name) throws Throwable {
        LOOKUP.findVirtual(EnthusiaStaffVelocityPlugin.class, name, MethodType.methodType(void.class))
                .invoke(plugin);
    }

    private static MethodHandles.Lookup privateLookup() {
        try {
            return MethodHandles.privateLookupIn(EnthusiaStaffVelocityPlugin.class, MethodHandles.lookup());
        } catch (IllegalAccessException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static void set(EnthusiaStaffVelocityPlugin plugin, String name, Class<?> type, Object value)
            throws ReflectiveOperationException {
        LOOKUP.findVarHandle(EnthusiaStaffVelocityPlugin.class, name, type).set(plugin, value);
    }

    @SuppressWarnings("unchecked")
    private static void setMode(EnthusiaStaffVelocityPlugin plugin, OperationalMode mode)
            throws ReflectiveOperationException {
        var authority = (AtomicReference<OperationalMode>) LOOKUP.findVarHandle(
                EnthusiaStaffVelocityPlugin.class, "authorityMode", AtomicReference.class).get(plugin);
        authority.set(mode);
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(Thread.currentThread().getContextClassLoader(),
                new Class<?>[]{type}, handler));
    }

    private record Fixture(EnthusiaStaffVelocityPlugin plugin, Player player, List<String> calls) {
    }
}
