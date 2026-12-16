package net.enthusia.staff.integration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import net.enthusia.staff.common.IdempotencyKey;
import net.enthusia.staff.common.security.ProtectedNetworkIdentity;
import net.enthusia.staff.domain.alt.AltRelationshipState;
import net.enthusia.staff.domain.alt.NetworkIdentityObservationResult;
import net.enthusia.staff.domain.alt.NetworkIdentityRetentionResult;
import net.enthusia.staff.domain.auth.Actor;
import net.enthusia.staff.domain.auth.StaffRank;
import net.enthusia.staff.domain.moderation.DiscordMinecraftLinkSource;
import net.enthusia.staff.domain.moderation.DiscordUserId;
import net.enthusia.staff.domain.moderation.MainAccountSelectionSource;
import net.enthusia.staff.domain.moderation.MainMinecraftAccount;
import net.enthusia.staff.domain.sanction.ExactSanctionChangeRequest;
import net.enthusia.staff.domain.sanction.ExactSanctionChangeResult;
import net.enthusia.staff.domain.sanction.SanctionActionLimits;
import net.enthusia.staff.domain.sanction.SanctionChangeAction;
import net.enthusia.staff.persistence.JdbcDiscordModerationPersistenceStore;
import net.enthusia.staff.persistence.JdbcNetworkIdentityStore;
import net.enthusia.staff.persistence.MariaDb;
import net.enthusia.staff.persistence.MariaDbRuntime;
import net.enthusia.staff.persistence.ModerationPersistenceException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class NetworkIdentityStoreIntegrationTest {
    private static final String SOURCE_NAME = "Source";
    private static final String ALT_EXCEPTION_PREFIX = "alt-exception:";
    private static final String STATUS_COLUMN = "status";
    private static final String ACTIVE_STATUS = "ACTIVE";
    private static final String LINK_REVOKED_EVENT = "DISCORD_LINK_SANCTION_REVOKED";
    private static final String REVOKED_STATUS = "REVOKED";
    private static final String INHERITED_EVENT = "INHERITED";
    private static final String NETWORK_SUFFIX = ":network";
    private static final String DISCORD_SUFFIX = ":discord";
    private static final String JOINING_NAME = "Joining";
    private static final String GET_CONNECTION_METHOD = "getConnection";
    private static final String EXECUTE_QUERY_METHOD = "executeQuery";
    private static final int NO_ARGUMENTS = 0;

    @Container
    private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>("mariadb:11.8.3")
            .withDatabaseName("enthusia_staff_identity_store_test")
            .withUsername("enthusia_test")
            .withPassword("enthusia_test_password");

    private HikariDataSource dataSource;

    @BeforeAll
    static void migrate() {
        try (MariaDbRuntime runtime = MariaDb.initialize(MariaDbIntegrationSupport.databaseConfig(DATABASE))) {
            runtime.operationalStateStore().current();
        }
    }

    @BeforeEach
    void setUp() throws SQLException {
        dataSource = dataSource();
        clearFixtures();
    }

    @AfterEach
    void tearDown() {
        dataSource.close();
    }

    @Test
    void confirmedRelationshipInheritsExactRemainingSanctionOnlyOnce() throws Exception {
        Instant now = Instant.parse("2026-08-07T14:00:00Z");
        Instant expiration = now.plus(Duration.ofDays(2));
        UUID actor = UUID.randomUUID();
        UUID source = UUID.randomUUID();
        UUID joining = UUID.randomUUID();
        UUID sourceSanction = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, actor, "Moderator", now.minusSeconds(60));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, source, SOURCE_NAME, now.minusSeconds(60));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, joining, JOINING_NAME, now.minusSeconds(60));
        MariaDbIntegrationSupport.insertCase(DATABASE, "ALTCASE000000001", source, actor, now.minusSeconds(30));
        MariaDbIntegrationSupport.insertSanction(
                DATABASE,
                sourceSanction,
                "ALTCASE000000001",
                source,
                "BAN",
                ACTIVE_STATUS,
                now.minusSeconds(30),
                expiration
        );
        JdbcNetworkIdentityStore store = store();
        ProtectedNetworkIdentity identity = identity(1, (byte) 11);

        store.observeAndInherit(source, identity, now, false);
        assertTrue(store.setRelationship(
                source,
                joining,
                AltRelationshipState.CONFIRMED_ALT,
                actor,
                now.plusSeconds(1),
                "Confirmed account ownership from independent evidence"
        ));

        NetworkIdentityObservationResult first = store.observeAndInherit(
                joining,
                identity,
                now.plusSeconds(2),
                false
        );
        NetworkIdentityObservationResult duplicate = store.observeAndInherit(
                joining,
                identity,
                now.plusSeconds(3),
                false
        );

        assertEquals(1, first.inheritedSanctions());
        assertEquals(0, duplicate.inheritedSanctions());
        assertEquals(1, inheritedSanctionCount(joining, sourceSanction));
        assertEquals(expiration, inheritedExpiration(joining, sourceSanction));
        assertInheritedNetworkPayload("inherit:" + joining + ":" + sourceSanction + NETWORK_SUFFIX, joining);
        assertTrue(store.setRelationship(source, joining, AltRelationshipState.SHARED_HOUSEHOLD,
                actor, now.plusSeconds(8), "Later verified separate household members"));
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                    SELECT status FROM sanctions WHERE target_id = ? AND inherited_from = ?
                    """)) {
            statement.setBytes(1, MariaDbIntegrationSupport.uuidBytes(joining));
            statement.setBytes(2, MariaDbIntegrationSupport.uuidBytes(sourceSanction));
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                assertEquals(REVOKED_STATUS, result.getString(STATUS_COLUMN),
                        "verified household exception must reverse existing inherited ban");
            }
        }
    }

    private void assertInheritedNetworkPayload(String key, UUID target) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                    SELECT message_type, payload_json FROM network_outbox
                    WHERE idempotency_key = ?
                    """)) {
            statement.setString(1, key);
            try (ResultSet row = statement.executeQuery()) {
                assertTrue(row.next(), "inherited sanctions must emit online effects, not only cache refresh");
                assertEquals("PUNISHMENT_CREATED", row.getString("message_type"));
                var payload = assertDoesNotThrow(() -> new ObjectMapper().readTree(row.getString("payload_json")));
                assertEquals(target.toString(), payload.path("targetId").asText());
                assertEquals("BAN", payload.path("sanctionTypes").get(0).asText());
                assertTrue(payload.has("issuedAt"));
                assertTrue(payload.has("publicReason"));
                assertFalse(payload.has("rawIp"));
                assertFalse(row.next());
            }
        }
    }

    @Test
    void confirmedAltReactivatesOnlyAfterRevisionBoundAutomaticRevocation() throws SQLException {
        Instant now = Instant.parse("2026-10-10T19:30:00Z");
        UUID reviewer = UUID.randomUUID();
        UUID source = UUID.randomUUID();
        UUID alt = UUID.randomUUID();
        UUID sanction = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, reviewer, "DowngradeReviewer", now.minusSeconds(90));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, source, "DowngradeSource", now.minusSeconds(90));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, alt, "DowngradeAlt", now.minusSeconds(90));
        String caseId = "ALTDOWNGRADE0001";
        MariaDbIntegrationSupport.insertCase(DATABASE, caseId, source, reviewer, now.minusSeconds(40));
        MariaDbIntegrationSupport.insertSanction(DATABASE, sanction, caseId, source,
                "BAN", ACTIVE_STATUS, now.minusSeconds(30), now.plusSeconds(900));
        JdbcNetworkIdentityStore store = store();
        assertTrue(store.setRelationship(source, alt, AltRelationshipState.CONFIRMED_ALT,
                reviewer, now, "Manually established same-person relationship"));
        assertEquals(1, store.observeConnectedAlts(alt, now.plusSeconds(1), false).inheritedSanctions());
        UUID child = derivedSanctionId(alt, sanction);
        assertTrue(store.setRelationship(source, alt, AltRelationshipState.LOW_CONFIDENCE,
                reviewer, now.plusSeconds(2), "Evidence disproved confirmed alt"));
        assertDerivedState(alt, sanction, REVOKED_STATUS, 1);
        assertTrue(store.setRelationship(source, alt, AltRelationshipState.CONFIRMED_ALT,
                reviewer, now.plusSeconds(3), "Independent evidence reconfirmed relationship"));
        assertReactivation(alt, sanction, now.plusSeconds(4), 2, 2);
        assertEquals(child, derivedSanctionId(alt, sanction));
    }

    @Test
    void verifiedSameDiscordAccountsShareBanAndBothMuteTypesAcrossDifferentNetworks() throws SQLException {
        Instant now = Instant.parse("2026-10-10T19:00:00Z");
        UUID moderator = UUID.randomUUID();
        UUID source = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID third = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, moderator, "StaffReviewer", now.minusSeconds(100));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, source, "OneAccount", now.minusSeconds(100));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, second, "TwoAccount", now.minusSeconds(100));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, third, "ThreeAccount", now.minusSeconds(100));
        String caseId = "ALTLINKCASE00001";
        MariaDbIntegrationSupport.insertCase(DATABASE, caseId, source, moderator, now.minusSeconds(30));
        UUID ban = UUID.randomUUID();
        UUID mute = UUID.randomUUID();
        UUID publicMute = UUID.randomUUID();
        MariaDbIntegrationSupport.insertSanction(DATABASE, ban, caseId, source,
                "BAN", ACTIVE_STATUS, now.minusSeconds(20), now.plusSeconds(900));
        MariaDbIntegrationSupport.insertSanction(DATABASE, mute, caseId, source,
                "MUTE", ACTIVE_STATUS, now.minusSeconds(20), now.plusSeconds(900));
        MariaDbIntegrationSupport.insertSanction(DATABASE, publicMute, caseId, source,
                "PUBLIC_MUTE", ACTIVE_STATUS, now.minusSeconds(20), now.plusSeconds(900));

        JdbcDiscordModerationPersistenceStore accounts = new JdbcDiscordModerationPersistenceStore(dataSource);
        DiscordUserId shared = new DiscordUserId("18446744073709550013");
        accounts.link(shared, source, DiscordMinecraftLinkSource.STAFF_RECOVERY, "test-link-" + source, now);
        accounts.link(shared, second, DiscordMinecraftLinkSource.STAFF_RECOVERY, "test-link-" + second, now);
        accounts.link(shared, third, DiscordMinecraftLinkSource.STAFF_RECOVERY, "test-link-" + third, now);

        NetworkIdentityObservationResult first = store().observeConnectedAlts(second, now.plusSeconds(3), false);
        NetworkIdentityObservationResult secondJoin = store().observeConnectedAlts(third, now.plusSeconds(4), false);
        assertEquals(3, first.inheritedSanctions());
        assertEquals(3, secondJoin.inheritedSanctions());
        assertEquals(0, store().observeConnectedAlts(third, now.plusSeconds(5), false).inheritedSanctions());
        for (UUID other : new UUID[]{second, third}) {
            assertEquals(1, inheritedSanctionCount(other, ban));
            assertEquals(1, inheritedSanctionCount(other, mute));
            assertEquals(1, inheritedSanctionCount(other, publicMute));
            assertEquals(0, relationshipCount(other));
        }
    }

    @Test
    void verifiedDiscordUnlinkAtomicallyRevokesUnsupportedInheritedBanAndEmitsEffects() throws SQLException {
        Instant now = Instant.parse("2026-10-10T21:00:00Z");
        VerifiedPair pair = verifiedPair(now, "ALTLINKUNLINK001", "Unlink", "18446744073709550071");
        OutboxKeys before = outboxKeys();
        assertEquals(0, store().observeConnectedAlts(pair.alt(), now.plusSeconds(1), true).inheritedSanctions());
        assertEquals(0, inheritedSanctionCount(pair.alt(), pair.sanction()));
        assertEquals(before, outboxKeys());
        assertEquals(1, store().observeConnectedAlts(pair.alt(), now.plusSeconds(2), false).inheritedSanctions());
        assertEquals(1, inheritedSanctionCount(pair.alt(), pair.sanction()));

        var result = pair.accounts().unlink(pair.discord(), pair.alt(), pair.altRevision(),
                "unlink-derived-" + pair.alt(), now.plusSeconds(3));
        assertTrue(result.link().unlinkedAt().isPresent());
        assertTrue(pair.accounts().currentLink(pair.alt()).isEmpty());
        assertDerivedState(pair, REVOKED_STATUS, 1);
        assertDerivedEventCount(pair, LINK_REVOKED_EVENT, 1);
        assertOutboxRevocations(1);
        assertOriginalSanctionActive(pair.sanction());
        assertTrue(pair.accounts().unlink(pair.discord(), pair.alt(), pair.altRevision(),
                "unlink-derived-" + pair.alt(), now.plusSeconds(3)).replayed());
        assertEquals(0, store().observeConnectedAlts(pair.alt(), now.plusSeconds(4), false).inheritedSanctions());

        pair.accounts().link(pair.discord(), pair.alt(), DiscordMinecraftLinkSource.STAFF_RECOVERY,
                "unlink-relink-" + pair.alt(), now.plusSeconds(5));
        assertReactivation(pair.alt(), pair.sanction(), now.plusSeconds(6), 2, 2);
        assertOutboxRevocations(1);

        manuallyRevoke(pair, now.plusSeconds(8), now.plusSeconds(8), UUID.randomUUID());
        assertVerifiedReactivation(pair, now.plusSeconds(9), 4, 3);
    }

    @Test
    void reassignmentRollsBackLinkSanctionAndBothOutboxesWhenDiscordDeliveryInsertFails() throws SQLException {
        Instant now = Instant.parse("2026-10-10T21:15:00Z");
        VerifiedPair pair = verifiedPair(now, "0000000000000080", "Rollback", "18446744073709550080");
        var replacement = new DiscordUserId("18446744073709550081");
        assertEquals(1, store().observeConnectedAlts(pair.alt(), now.plusSeconds(2), false).inheritedSanctions());
        OutboxKeys before = outboxKeys();
        String operation = "reassign-rollback-" + pair.alt();
        Instant reassignedAt = now.plusSeconds(3);
        forceDiscordOutboxFailure();
        try {
            assertThrows(ModerationPersistenceException.class, () -> pair.accounts().reassign(
                    replacement, pair.alt(), Optional.empty(), operation, reassignedAt));
            assertEquals(pair.discord(), pair.accounts().currentLink(pair.alt()).orElseThrow().link().discordUserId());
            assertEquals(pair.altRevision(), pair.accounts().currentLink(pair.alt()).orElseThrow().revision());
            assertDerivedState(pair, ACTIVE_STATUS, 0);
            assertDerivedEventCount(pair, LINK_REVOKED_EVENT, 0);
            assertEquals(before, outboxKeys());
        } finally {
            dropDiscordOutboxFailure();
        }
        pair.accounts().reassign(replacement, pair.alt(), Optional.empty(), operation, reassignedAt);
        assertEquals(replacement, pair.accounts().currentLink(pair.alt()).orElseThrow().link().discordUserId());
        assertDerivedState(pair, REVOKED_STATUS, 1);
        assertOriginalSanctionActive(pair.sanction());
        assertOutboxRevocations(1);
        OutboxKeys after = outboxKeys();
        pair.accounts().reassign(replacement, pair.alt(), Optional.empty(), operation, reassignedAt);
        assertEquals(after, outboxKeys());
        assertDerivedEventCount(pair, LINK_REVOKED_EVENT, 1);
    }

    private void forceDiscordOutboxFailure() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             java.sql.Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TRIGGER fail_verified_reassignment_outbox BEFORE INSERT ON discord_outbox
                    FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'forced reconciliation outbox failure'
                    """);
        }
    }

    private void dropDiscordOutboxFailure() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             java.sql.Statement statement = connection.createStatement()) {
            statement.executeUpdate("DROP TRIGGER IF EXISTS fail_verified_reassignment_outbox");
        }
    }

    @Test
    void clockSkewCannotReactivateManualRevocationWithoutVerifiedLinkLaterTimestamp() throws SQLException {
        assertManualRevocationRequiresVerifiedLink(Instant.parse("2026-10-10T23:00:00Z"), 31);
    }

    @Test
    void clockSkewCannotReactivateManualRevocationWithoutVerifiedLinkEqualTimestamp() throws SQLException {
        assertManualRevocationRequiresVerifiedLink(Instant.parse("2026-10-10T23:10:00Z"), 30);
    }

    private void assertManualRevocationRequiresVerifiedLink(Instant now, long automaticEventOffset)
            throws SQLException {
        VerifiedPair pair = verifiedPair(now, "ALTLINKCLOCK001", "Clock", "18446744073709550074");
        assertEquals(1, store().observeConnectedAlts(pair.alt(), now.plusSeconds(2), false).inheritedSanctions());
        pair.accounts().unlink(pair.discord(), pair.alt(), pair.altRevision(),
                "clock-unlink-" + pair.alt(), now.plusSeconds(3));
        relinkAltAndInherit(pair, now.plusSeconds(5));

        // The manual action is physically last. Two database clocks can record an
        // earlier automatic event at a later OR equal occurred_at than this action.
        // An all-zero manual event UUID makes the equal-timestamp ordering deterministic.
        manuallyRevoke(pair, now.plusSeconds(8), now.plusSeconds(30), new UUID(0, 0));
        skewAutomaticUnlinkEventTimestamp(pair, now.plusSeconds(automaticEventOffset));
        assertAutomaticEventSortsAfterManualRevocation(pair);
        assertDerivedState(pair, REVOKED_STATUS, 3);

        // Independently confirmed relationships do not get the verified-account override.
        // Old automatic evidence cannot authorize an unverified reactivation.
        long revision = pair.accounts().currentLink(pair.alt()).orElseThrow().revision();
        pair.accounts().unlink(pair.discord(), pair.alt(), revision,
                "clock-unlink-again-" + pair.alt(), now.plusSeconds(31));
        assertTrue(store().setRelationship(pair.source(), pair.alt(), AltRelationshipState.CONFIRMED_ALT,
                pair.reviewer(), now.plusSeconds(31), "Independent staff-confirmed relationship"));
        OutboxKeys before = outboxKeys();
        assertEquals(0, store().observeConnectedAlts(pair.alt(), now.plusSeconds(32), false).inheritedSanctions());
        assertDerivedState(pair, REVOKED_STATUS, 3);
        assertDerivedEventCount(pair, INHERITED_EVENT, 2);
        assertEquals(before, outboxKeys(), "unverified relation must not override manual revocation");

        pair.accounts().link(pair.discord(), pair.alt(), DiscordMinecraftLinkSource.STAFF_RECOVERY,
                "clock-relink-again-" + pair.alt(), now.plusSeconds(33));
        assertVerifiedReactivation(pair, now.plusSeconds(34), 4, 3);
    }

    private void assertVerifiedReactivation(VerifiedPair pair, Instant now, long revision, int count)
            throws SQLException {
        assertReactivation(pair.alt(), pair.sanction(), now, revision, count);
    }

    private void assertReactivation(UUID alt, UUID sanction, Instant now, long revision, int count)
            throws SQLException {
        OutboxKeys before = outboxKeys();
        assertEquals(0, store().observeConnectedAlts(alt, now, true).inheritedSanctions(),
                "suppressed observations must not apply inherited sanctions");
        assertEquals(before, outboxKeys());
        assertDerivedState(alt, sanction, REVOKED_STATUS, revision - 1);
        assertDerivedEventCount(alt, sanction, INHERITED_EVENT, count - 1);
        assertEquals(1, store().observeConnectedAlts(alt, now, false).inheritedSanctions());
        assertDerivedState(alt, sanction, ACTIVE_STATUS, revision);
        assertDerivedEventCount(alt, sanction, INHERITED_EVENT, count);
        assertOriginalSanctionActive(sanction);
        String key = "inherit:" + alt + ":" + sanction + ":reactivate:" + revision;
        Set<String> network = new HashSet<>(before.network());
        network.add(key + NETWORK_SUFFIX);
        Set<String> discord = new HashSet<>(before.discord());
        discord.add(key + DISCORD_SUFFIX);
        discord.add(key + ":alt-review");
        OutboxKeys after = new OutboxKeys(network, discord);
        assertEquals(after, outboxKeys());
        assertInheritedNetworkPayload(key + NETWORK_SUFFIX, alt);
        assertEquals(0, store().observeConnectedAlts(alt, now.plusSeconds(1), false).inheritedSanctions());
        assertEquals(after, outboxKeys(), "replay must not duplicate enforcement");
    }

    @Test
    void verifiedRelinkSharesActiveSourceAfterStaffRevokesAlreadyRevokedChild() throws SQLException {
        Instant now = Instant.now();
        VerifiedPair pair = verifiedPair(now, "0000000000000076", "RevChild", "18446744073709550076");
        assertEquals(1, store().observeConnectedAlts(pair.alt(), now.plusSeconds(2), false).inheritedSanctions());
        pair.accounts().unlink(pair.discord(), pair.alt(), pair.altRevision(),
                "staff-revoke-unlink-" + pair.alt(), now.plusSeconds(3));
        UUID child = derivedSanctionId(pair);
        var noChange = assertInstanceOf(ExactSanctionChangeResult.NoChange.class,
                revokeExact(pair, child, 1, "already-revoked"));
        assertEquals("ALREADY_REVOKED", noChange.code());
        assertDerivedState(pair, REVOKED_STATUS, 1);
        relinkAltAndInherit(pair, now.plusSeconds(5));
        assertDerivedState(pair, ACTIVE_STATUS, 2);
        assertInstanceOf(ExactSanctionChangeResult.Applied.class,
                revokeExact(pair, child, 2, "linked-child"));
        assertDerivedState(pair, REVOKED_STATUS, 3);
        assertVerifiedReactivation(pair, now.plusSeconds(8), 4, 3);
    }

    @Test
    void verifiedLinkDoesNotReapplyRevokedSourceSanction() throws SQLException {
        Instant now = Instant.now();
        VerifiedPair pair = verifiedPair(now, "0000000000000077", "RevSource", "18446744073709550077");
        assertEquals(1, store().observeConnectedAlts(pair.alt(), now.plusSeconds(2), false).inheritedSanctions());
        assertInstanceOf(ExactSanctionChangeResult.Applied.class,
                revokeExact(pair, derivedSanctionId(pair), 0, "child"));
        assertDerivedState(pair, REVOKED_STATUS, 1);
        assertInstanceOf(ExactSanctionChangeResult.Applied.class,
                revokeExact(pair, pair.sanction(), 0, "source"));
        OutboxKeys before = outboxKeys();
        assertEquals(0, store().observeConnectedAlts(pair.alt(), now.plusSeconds(5), false).inheritedSanctions());
        assertEquals(before, outboxKeys());
        assertDerivedEventCount(pair, INHERITED_EVENT, 1);
    }

    @Test
    void verifiedLinkDoesNotReapplyExpiredSourceSanction() throws SQLException {
        Instant now = Instant.parse("2026-10-10T23:40:00Z");
        VerifiedPair pair = verifiedPair(now, "ALTLINKEXPIRED01", "Expired", "18446744073709550078");
        assertEquals(1, store().observeConnectedAlts(pair.alt(), now.plusSeconds(2), false).inheritedSanctions());
        manuallyRevoke(pair, now.plusSeconds(3), now.plusSeconds(3), UUID.randomUUID());
        OutboxKeys before = outboxKeys();
        assertEquals(0, store().observeConnectedAlts(pair.alt(), now.plusSeconds(901), false).inheritedSanctions());
        assertDerivedState(pair, REVOKED_STATUS, 1);
        assertEquals(before, outboxKeys());
    }

    private UUID derivedSanctionId(VerifiedPair pair) throws SQLException {
        return derivedSanctionId(pair.alt(), pair.sanction());
    }

    private UUID derivedSanctionId(UUID alt, UUID sanction) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT sanction_id FROM sanctions WHERE target_id = ? AND inherited_from = ?")) {
            statement.setBytes(1, MariaDbIntegrationSupport.uuidBytes(alt));
            statement.setBytes(2, MariaDbIntegrationSupport.uuidBytes(sanction));
            try (ResultSet rows = statement.executeQuery()) {
                assertTrue(rows.next());
                ByteBuffer bytes = ByteBuffer.wrap(rows.getBytes("sanction_id"));
                UUID id = new UUID(bytes.getLong(), bytes.getLong());
                assertFalse(rows.next());
                return id;
            }
        }
    }

    private ExactSanctionChangeResult revokeExact(VerifiedPair pair, UUID sanction, long revision, String suffix) {
        var request = new ExactSanctionChangeRequest(
                new IdempotencyKey("verified-share-revoke-" + sanction + "-" + suffix),
                sanction, revision, new Actor(pair.reviewer(), "Integration Reviewer", StaffRank.FOUNDER),
                SanctionChangeAction.REVOKE, Optional.empty(), "Staff revokes exact sanction in integration test",
                Optional.empty(), Optional.empty(), "PAPER", true);
        try (MariaDbRuntime runtime = MariaDb.initialize(MariaDbIntegrationSupport.databaseConfig(DATABASE))) {
            return runtime.sanctionMutationStore().applyExact(request, new SanctionActionLimits(10, 1000, true));
        }
    }

    @Test
    void unlinkingSanctionSourceRevokesItsPeerButPreservesTheOriginalBan() throws SQLException {
        Instant now = Instant.parse("2026-10-10T23:20:00Z");
        VerifiedPair pair = verifiedPair(now, "ALTLINKSOURCE001", "Source", "18446744073709550075");
        assertEquals(1, store().observeConnectedAlts(pair.alt(), now.plusSeconds(2), false).inheritedSanctions());
        assertEquals(pair.source(), pair.accounts().subjectForDiscord(pair.discord()).orElseThrow()
                .subject().mainMinecraftAccount().orElseThrow().playerId());
        var replacement = Optional.of(new MainMinecraftAccount(pair.alt(), MainAccountSelectionSource.AUTOMATIC));
        var unlinked = pair.accounts().unlink(pair.discord(), pair.source(), pair.sourceRevision(),
                replacement, "unlink-original-" + pair.source(), now.plusSeconds(3));
        assertTrue(unlinked.link().unlinkedAt().isPresent());
        assertTrue(pair.accounts().currentLink(pair.source()).isEmpty());
        assertEquals(pair.alt(), pair.accounts().subjectForDiscord(pair.discord()).orElseThrow()
                .subject().mainMinecraftAccount().orElseThrow().playerId());
        assertDerivedState(pair, REVOKED_STATUS, 1);
        assertOriginalSanctionActive(pair.sanction());
        assertTrue(pair.accounts().unlink(pair.discord(), pair.source(), pair.sourceRevision(),
                replacement, "unlink-original-" + pair.source(), now.plusSeconds(3)).replayed());
        assertOutboxRevocations(1);

        pair.accounts().link(pair.discord(), pair.source(), DiscordMinecraftLinkSource.STAFF_RECOVERY,
                "source-relink-" + pair.source(), now.plusSeconds(5));
        assertEquals(1, store().observeConnectedAlts(pair.alt(), now.plusSeconds(6), false).inheritedSanctions());
        assertDerivedState(pair, ACTIVE_STATUS, 2);
        assertOriginalSanctionActive(pair.sanction());
    }

    @Test
    void repeatedVerifiedUnlinkAfterRelinkRevokesAgainWithDistinctAuditKeys() throws SQLException {
        Instant now = Instant.parse("2026-10-10T22:00:00Z");
        VerifiedPair pair = verifiedPair(now, "ALTLINKCYCLE001", "Cycle", "18446744073709550073");
        assertEquals(1, store().observeConnectedAlts(pair.alt(), now.plusSeconds(2), false).inheritedSanctions());
        pair.accounts().unlink(pair.discord(), pair.alt(), pair.altRevision(),
                "cycle-first-unlink-" + pair.alt(), now.plusSeconds(3));
        assertOutboxRevocations(1);
        assertTrue(pair.accounts().unlink(pair.discord(), pair.alt(), pair.altRevision(),
                "cycle-first-unlink-" + pair.alt(), now.plusSeconds(3)).replayed());
        assertOutboxRevocations(1);

        var secondLink = pair.accounts().link(pair.discord(), pair.alt(),
                DiscordMinecraftLinkSource.STAFF_RECOVERY, "cycle-second-link-" + pair.alt(),
                now.plusSeconds(4));
        assertEquals(1, store().observeConnectedAlts(pair.alt(), now.plusSeconds(5), false)
                .inheritedSanctions());
        var secondUnlink = pair.accounts().unlink(pair.discord(), pair.alt(), secondLink.revision(),
                "cycle-second-unlink-" + pair.alt(), now.plusSeconds(6));
        assertTrue(secondUnlink.link().unlinkedAt().isPresent());
        assertOutboxRevocations(2);
        assertTrue(pair.accounts().unlink(pair.discord(), pair.alt(), secondLink.revision(),
                "cycle-second-unlink-" + pair.alt(), now.plusSeconds(6)).replayed());
        assertOutboxRevocations(2);
        assertTrue(pair.accounts().currentLink(pair.alt()).isEmpty());

        assertDerivedState(pair, REVOKED_STATUS, 3);
        assertDerivedEventCount(pair, LINK_REVOKED_EVENT, 2);
        assertEquals(0, store().observeConnectedAlts(pair.alt(), now.plusSeconds(7), false).inheritedSanctions());
    }

    private void assertDerivedState(VerifiedPair pair, String status, long revision) throws SQLException {
        assertDerivedState(pair.alt(), pair.sanction(), status, revision);
    }

    private void assertDerivedState(UUID alt, UUID sanction, String status, long revision) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement state = connection.prepareStatement("""
                    SELECT status, revision FROM sanctions WHERE target_id = ? AND inherited_from = ?
                    """)) {
            state.setBytes(1, MariaDbIntegrationSupport.uuidBytes(alt));
            state.setBytes(2, MariaDbIntegrationSupport.uuidBytes(sanction));
            try (ResultSet rows = state.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(status, rows.getString(STATUS_COLUMN));
                assertEquals(revision, rows.getLong("revision"));
                assertFalse(rows.next(), "relinks must reuse the same derived sanction row");
            }
        }
    }

    private VerifiedPair verifiedPair(Instant now, String caseId, String prefix, String discordId)
            throws SQLException {
        UUID reviewer = UUID.randomUUID();
        UUID source = UUID.randomUUID();
        UUID alt = UUID.randomUUID();
        UUID sanction = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, reviewer, prefix + "Staff", now.minusSeconds(100));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, source, prefix + "Source", now.minusSeconds(100));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, alt, prefix + "Alt", now.minusSeconds(100));
        MariaDbIntegrationSupport.insertCase(DATABASE, caseId, source, reviewer, now.minusSeconds(40));
        MariaDbIntegrationSupport.insertSanction(DATABASE, sanction, caseId, source,
                "BAN", ACTIVE_STATUS, now.minusSeconds(30), now.plusSeconds(900));
        var accounts = new JdbcDiscordModerationPersistenceStore(dataSource);
        var discord = new DiscordUserId(discordId);
        var sourceLink = accounts.link(discord, source, DiscordMinecraftLinkSource.STAFF_RECOVERY,
                prefix + "-source-" + source, now);
        var altLink = accounts.link(discord, alt, DiscordMinecraftLinkSource.STAFF_RECOVERY,
                prefix + "-alt-" + alt, now.plusSeconds(1));
        return new VerifiedPair(reviewer, source, alt, sanction, accounts, discord,
                sourceLink.revision(), altLink.revision());
    }

    private void relinkAltAndInherit(VerifiedPair pair, Instant linkedAt) {
        pair.accounts().link(pair.discord(), pair.alt(), DiscordMinecraftLinkSource.STAFF_RECOVERY,
                "relink-" + pair.alt(), linkedAt);
        assertEquals(1, store().observeConnectedAlts(pair.alt(), linkedAt.plusSeconds(1), false)
                .inheritedSanctions());
    }

    private void assertDerivedEventCount(VerifiedPair pair, String eventType, int expected) throws SQLException {
        assertDerivedEventCount(pair.alt(), pair.sanction(), eventType, expected);
    }

    private void assertDerivedEventCount(UUID alt, UUID sanction, String eventType, int expected) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement events = connection.prepareStatement("""
                    SELECT COUNT(*) AS total, COUNT(DISTINCT idempotency_key) AS unique_keys
                    FROM sanction_events WHERE event_type = ?
                    AND sanction_id IN (
                      SELECT sanction_id FROM sanctions WHERE target_id = ? AND inherited_from = ?)
                    """)) {
            events.setString(1, eventType);
            events.setBytes(2, MariaDbIntegrationSupport.uuidBytes(alt));
            events.setBytes(3, MariaDbIntegrationSupport.uuidBytes(sanction));
            try (ResultSet rows = events.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(expected, rows.getInt("total"));
                assertEquals(expected, rows.getInt("unique_keys"));
            }
        }
    }

    private void manuallyRevoke(VerifiedPair pair, Instant endedAt, Instant recordedAt, UUID eventId)
            throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement revoke = connection.prepareStatement("""
                    UPDATE sanctions SET status = 'REVOKED', ended_at = ?, revision = revision + 1
                    WHERE target_id = ? AND inherited_from = ? AND status = 'ACTIVE'
                    """);
             PreparedStatement event = connection.prepareStatement("""
                    INSERT INTO sanction_events(event_id, sanction_id, event_type, actor_id,
                        occurred_at, reason, event_json, idempotency_key)
                    SELECT ?, sanction_id, 'MANUAL_REVOKED', ?, ?, 'Staff override', '{}', ?
                    FROM sanctions WHERE target_id = ? AND inherited_from = ?
                    """)) {
            connection.setAutoCommit(false);
            revoke.setTimestamp(1, Timestamp.from(endedAt));
            revoke.setBytes(2, MariaDbIntegrationSupport.uuidBytes(pair.alt()));
            revoke.setBytes(3, MariaDbIntegrationSupport.uuidBytes(pair.sanction()));
            assertEquals(1, revoke.executeUpdate());
            event.setBytes(1, MariaDbIntegrationSupport.uuidBytes(eventId));
            event.setBytes(2, MariaDbIntegrationSupport.uuidBytes(pair.reviewer()));
            event.setTimestamp(3, Timestamp.from(recordedAt));
            event.setString(4, "manual-override-" + pair.alt());
            event.setBytes(5, MariaDbIntegrationSupport.uuidBytes(pair.alt()));
            event.setBytes(6, MariaDbIntegrationSupport.uuidBytes(pair.sanction()));
            assertEquals(1, event.executeUpdate());
            connection.commit();
        }
    }

    private void skewAutomaticUnlinkEventTimestamp(VerifiedPair pair, Instant recordedAt) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement event = connection.prepareStatement("""
                    UPDATE sanction_events SET occurred_at = ?
                    WHERE event_type = 'DISCORD_LINK_SANCTION_REVOKED'
                    AND sanction_id IN (
                      SELECT sanction_id FROM sanctions WHERE target_id = ? AND inherited_from = ?)
                    """)) {
            event.setTimestamp(1, Timestamp.from(recordedAt));
            event.setBytes(2, MariaDbIntegrationSupport.uuidBytes(pair.alt()));
            event.setBytes(3, MariaDbIntegrationSupport.uuidBytes(pair.sanction()));
            assertEquals(1, event.executeUpdate());
        }
    }

    private void assertAutomaticEventSortsAfterManualRevocation(VerifiedPair pair) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement event = connection.prepareStatement("""
                    SELECT event_type FROM sanction_events WHERE sanction_id IN (
                      SELECT sanction_id FROM sanctions WHERE target_id = ? AND inherited_from = ?)
                    ORDER BY occurred_at DESC, event_id DESC LIMIT 1
                    """)) {
            event.setBytes(1, MariaDbIntegrationSupport.uuidBytes(pair.alt()));
            event.setBytes(2, MariaDbIntegrationSupport.uuidBytes(pair.sanction()));
            try (ResultSet rows = event.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(LINK_REVOKED_EVENT, rows.getString("event_type"));
            }
        }
    }

    private void assertOriginalSanctionActive(UUID sanction) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement state = connection.prepareStatement(
                     "SELECT status FROM sanctions WHERE sanction_id = ?")) {
            state.setBytes(1, MariaDbIntegrationSupport.uuidBytes(sanction));
            try (ResultSet rows = state.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(ACTIVE_STATUS, rows.getString(STATUS_COLUMN));
            }
        }
    }

    private void assertOutboxRevocations(int expected) throws SQLException {
        OutboxKeys all = outboxKeys();
        Set<String> network = revocationKeys(all.network());
        Set<String> discord = revocationKeys(all.discord());
        assertEquals(expected, network.size(), "network outbox revocation count");
        assertEquals(expected, discord.size(), "Discord outbox revocation count");
        Set<String> roots = new HashSet<>();
        for (String key : network) {
            assertTrue(key.startsWith(ALT_EXCEPTION_PREFIX) && key.endsWith(NETWORK_SUFFIX));
            assertTrue(roots.add(key.substring(0, key.length() - NETWORK_SUFFIX.length())));
        }
        for (String key : discord) {
            assertTrue(key.startsWith(ALT_EXCEPTION_PREFIX) && key.endsWith(DISCORD_SUFFIX));
            assertTrue(roots.remove(key.substring(0, key.length() - DISCORD_SUFFIX.length())));
        }
        assertTrue(roots.isEmpty(), "every revocation must have a distinct paired network/Discord key");
    }

    private static Set<String> revocationKeys(Set<String> keys) {
        Set<String> result = new HashSet<>();
        for (String key : keys) {
            if (key.startsWith(ALT_EXCEPTION_PREFIX)) {
                result.add(key);
            }
        }
        return result;
    }

    private OutboxKeys outboxKeys() throws SQLException {
        return new OutboxKeys(networkOutboxKeys(), discordOutboxKeys());
    }

    private Set<String> networkOutboxKeys() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT idempotency_key FROM network_outbox");
             ResultSet rows = statement.executeQuery()) {
            return readOutboxKeys(rows);
        }
    }

    private Set<String> discordOutboxKeys() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT idempotency_key FROM discord_outbox");
             ResultSet rows = statement.executeQuery()) {
            return readOutboxKeys(rows);
        }
    }

    private static Set<String> readOutboxKeys(ResultSet rows) throws SQLException {
        Set<String> keys = new HashSet<>();
        while (rows.next()) {
            assertTrue(keys.add(rows.getString("idempotency_key")), "duplicate outbox key");
        }
        return keys;
    }

    @Test
    void manuallyConfirmedAltRelationshipContinuesToSupportInheritanceAfterDiscordUnlink() throws SQLException {
        Instant now = Instant.parse("2026-10-10T21:10:00Z");
        UUID reviewer = UUID.randomUUID();
        UUID source = UUID.randomUUID();
        UUID linkedAlt = UUID.randomUUID();
        UUID sanction = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, reviewer, "ManualUnlinkStaff", now.minusSeconds(100));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, source, "ManualUnlinkSource", now.minusSeconds(100));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, linkedAlt, "ManualUnlinkAlt", now.minusSeconds(100));
        String caseId = "ALTLINKMANUAL001";
        MariaDbIntegrationSupport.insertCase(DATABASE, caseId, source, reviewer, now.minusSeconds(40));
        MariaDbIntegrationSupport.insertSanction(DATABASE, sanction, caseId, source,
                "BAN", ACTIVE_STATUS, now.minusSeconds(30), now.plusSeconds(900));
        var accounts = new JdbcDiscordModerationPersistenceStore(dataSource);
        var discord = new DiscordUserId("18446744073709550072");
        accounts.link(discord, source, DiscordMinecraftLinkSource.STAFF_RECOVERY,
                "manual-source-" + source, now);
        var altLink = accounts.link(discord, linkedAlt, DiscordMinecraftLinkSource.STAFF_RECOVERY,
                "manual-alt-" + linkedAlt, now.plusSeconds(1));
        assertTrue(store().setRelationship(source, linkedAlt,
                AltRelationshipState.CONFIRMED_ALT, reviewer, now.plusSeconds(2),
                "Independently verified account ownership"));
        assertEquals(1, store().observeConnectedAlts(linkedAlt, now.plusSeconds(3), false).inheritedSanctions());
        accounts.unlink(discord, linkedAlt, altLink.revision(),
                "manual-unlink-" + linkedAlt, now.plusSeconds(4));
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                    SELECT status FROM sanctions WHERE target_id = ? AND inherited_from = ?
                    """)) {
            statement.setBytes(1, MariaDbIntegrationSupport.uuidBytes(linkedAlt));
            statement.setBytes(2, MariaDbIntegrationSupport.uuidBytes(sanction));
            try (ResultSet rows = statement.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(ACTIVE_STATUS, rows.getString(STATUS_COLUMN));
            }
        }
    }

    @Test
    void manuallyConfirmedSiblingsOverrideCurrentVerifiedDiscordLink() throws SQLException {
        Instant now = Instant.parse("2026-10-10T20:00:00Z");
        UUID moderator = UUID.randomUUID();
        UUID source = UUID.randomUUID();
        UUID sibling = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, moderator, "Reviewer", now.minusSeconds(100));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, source, "Banned", now.minusSeconds(100));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, sibling, "Sibling", now.minusSeconds(100));
        String caseId = "ALTLINKCASE00002";
        MariaDbIntegrationSupport.insertCase(DATABASE, caseId, source, moderator, now.minusSeconds(30));
        UUID ban = UUID.randomUUID();
        MariaDbIntegrationSupport.insertSanction(DATABASE, ban, caseId, source,
                "BAN", ACTIVE_STATUS, now.minusSeconds(20), null);

        JdbcDiscordModerationPersistenceStore accounts = new JdbcDiscordModerationPersistenceStore(dataSource);
        DiscordUserId shared = new DiscordUserId("18446744073709550014");
        accounts.link(shared, source, DiscordMinecraftLinkSource.STAFF_RECOVERY, "sibling-source-" + source, now);
        accounts.link(shared, sibling, DiscordMinecraftLinkSource.STAFF_RECOVERY, "sibling-target-" + sibling, now);
        assertTrue(store().setRelationship(source, sibling, AltRelationshipState.SHARED_HOUSEHOLD,
                moderator, now, "Confirmed distinct siblings"));
        assertEquals(0, store().observeConnectedAlts(sibling, now.plusSeconds(1), false).inheritedSanctions());
        assertEquals(0, inheritedSanctionCount(sibling, ban));
    }

    @Test
    void manuallyAssignedNinetyPercentRelationshipInheritsWithoutNetworkOrDiscordMatch()
            throws SQLException {
        Instant now = Instant.parse("2026-10-10T20:30:00Z");
        UUID reviewer = UUID.randomUUID();
        UUID banned = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, reviewer, "Reviewer", now.minusSeconds(100));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, banned, "AccountOne", now.minusSeconds(100));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, other, "AccountTwo", now.minusSeconds(100));
        String caseId = "ALTLINKCASE00003";
        MariaDbIntegrationSupport.insertCase(DATABASE, caseId, banned, reviewer, now.minusSeconds(30));
        UUID sanction = UUID.randomUUID();
        MariaDbIntegrationSupport.insertSanction(DATABASE, sanction, caseId, banned,
                "BAN", ACTIVE_STATUS, now.minusSeconds(20), null);

        assertTrue(store().setRelationship(banned, other, AltRelationshipState.CONFIDENT,
                reviewer, now, "Evidence under the automatic threshold"));
        assertEquals(0, store().observeConnectedAlts(other, now.plusSeconds(1), false).inheritedSanctions());
        assertTrue(store().setRelationship(banned, other, AltRelationshipState.VERY_CONFIDENT,
                reviewer, now.plusSeconds(2), "Additional independent evidence now confirmed"));
        assertEquals(1, store().observeConnectedAlts(other, now.plusSeconds(3), false).inheritedSanctions());
        assertEquals(1, inheritedSanctionCount(other, sanction));
    }

    @Test
    void simultaneousPlayLowersAutomaticConfidenceAndNeverOverridesManualDecisions() throws SQLException {
        Instant now = Instant.parse("2026-08-07T15:00:00Z");
        UUID actor = UUID.randomUUID();
        UUID source = UUID.randomUUID();
        UUID joining = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, actor, "Admin", now.minusSeconds(60));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, source, SOURCE_NAME, now.minusSeconds(60));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, joining, JOINING_NAME, now.minusSeconds(60));
        setCurrentServer(source, "SMP");
        JdbcNetworkIdentityStore store = store();
        ProtectedNetworkIdentity identity = identity(1, (byte) 12);

        store.observeAndInherit(source, identity, now, false);
        NetworkIdentityObservationResult observation = store.observeAndInherit(
                joining,
                identity,
                now.plusSeconds(1),
                false
        );

        assertFalse(observation.evidenceSuppressed());
        assertEquals(AltRelationshipState.LOW_CONFIDENCE, relationshipState(source, joining));
        assertEquals(1, evidenceCount(source, joining, "SIMULTANEOUS_PLAY"));

        assertTrue(store.setRelationship(
                source,
                joining,
                AltRelationshipState.CONFIRMED_ALT,
                actor,
                now.plusSeconds(2),
                "Staff confirmed ownership after investigation"
        ));
        store.observeAndInherit(joining, identity, now.plus(Duration.ofDays(1)).plusSeconds(3), false);
        assertEquals(AltRelationshipState.CONFIRMED_ALT, relationshipState(source, joining));
    }

    @Test
    void newSharedNetworkAccountWithoutHighConfidenceOnlyAlerts() throws SQLException {
        Instant now = Instant.parse("2026-08-07T15:15:00Z");
        AltInheritanceFixture fixture = automaticInheritanceFixture(now, (byte) 21, "ALTCASE000000021");

        NetworkIdentityObservationResult first = store().observeAndInherit(
                fixture.joining(), fixture.identity(), now, false
        );
        NetworkIdentityObservationResult retry = store().observeAndInherit(
                fixture.joining(), fixture.identity(), now.plusSeconds(1), false
        );

        assertEquals(0, first.inheritedSanctions());
        assertEquals(0, retry.inheritedSanctions());
        assertEquals(0, inheritedSanctionCount(fixture.joining(), fixture.sourceSanction()));
        assertTrue(first.alertsCreated() > 0);
    }

    @Test
    void concurrentSourceLoginAfterMatchDiscoveryPreventsAutomaticInheritance() throws Exception {
        Instant now = Instant.parse("2026-08-07T15:30:00Z");
        AltInheritanceFixture fixture = automaticInheritanceFixture(now, (byte) 22, "ALTCASE000000022");
        CountDownLatch matched = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        JdbcNetworkIdentityStore paused = pausedMatchStore(matched, resume);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<NetworkIdentityObservationResult> observation = executor.submit(() -> paused.observeAndInherit(
                    fixture.joining(), fixture.identity(), now, false
            ));
            assertTrue(matched.await(10, TimeUnit.SECONDS));
            setCurrentServer(fixture.source(), "SMP");
            resume.countDown();

            NetworkIdentityObservationResult result = observation.get(20, TimeUnit.SECONDS);
            assertEquals(0, result.inheritedSanctions());
            assertEquals(AltRelationshipState.LOW_CONFIDENCE,
                    relationshipState(fixture.source(), fixture.joining()));
            assertEquals(1, evidenceCount(fixture.source(), fixture.joining(), "SIMULTANEOUS_PLAY"));
            assertEquals(0, inheritedSanctionCount(fixture.joining(), fixture.sourceSanction()));
        } finally {
            resume.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentSourceLogoutDoesNotUpgradeTransientSimultaneousPlayToAutomaticInheritance() throws Exception {
        Instant now = Instant.parse("2026-08-07T15:45:00Z");
        AltInheritanceFixture fixture = automaticInheritanceFixture(now, (byte) 23, "ALTCASE000000023");
        setCurrentServer(fixture.source(), "SMP");
        CountDownLatch matched = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        JdbcNetworkIdentityStore paused = pausedMatchStore(matched, resume);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<NetworkIdentityObservationResult> observation = executor.submit(() -> paused.observeAndInherit(
                    fixture.joining(), fixture.identity(), now, false
            ));
            assertTrue(matched.await(10, TimeUnit.SECONDS));
            clearCurrentServer(fixture.source());
            resume.countDown();

            NetworkIdentityObservationResult result = observation.get(20, TimeUnit.SECONDS);
            assertEquals(0, result.inheritedSanctions());
            assertEquals(AltRelationshipState.LOW_CONFIDENCE,
                    relationshipState(fixture.source(), fixture.joining()));
            assertEquals(1, evidenceCount(fixture.source(), fixture.joining(), "SIMULTANEOUS_PLAY"));
        } finally {
            resume.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void oppositeDirectionObservationsUseOneDeterministicPlayerLockOrder() throws Exception {
        Instant now = Instant.parse("2026-08-07T15:50:00Z");
        UUID first = UUID.fromString("00000000-0000-0000-0000-000000000010");
        UUID second = UUID.fromString("00000000-0000-0000-0000-000000000020");
        ProtectedNetworkIdentity identity = identity(1, (byte) 24);
        MariaDbIntegrationSupport.insertPlayer(DATABASE, first, "FirstLock", now.minusSeconds(60));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, second, "SecondLock", now.minusSeconds(60));
        insertToken(first, identity, now.minusSeconds(10));
        insertToken(second, identity, now.minusSeconds(10));
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> firstObservation = executor.submit(() -> observeAfter(start, first, identity, now));
            Future<?> secondObservation = executor.submit(() -> observeAfter(start, second, identity, now));
            start.countDown();
            firstObservation.get(20, TimeUnit.SECONDS);
            secondObservation.get(20, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        assertEquals(1, relationshipCount(first));
        assertEquals(1, evidenceCount(first, second, "SAME_NETWORK"));
    }

    @Test
    void broadSharedNetworkSuppressesAutomaticGraphExpansion() throws SQLException {
        Instant now = Instant.parse("2026-08-07T16:00:00Z");
        ProtectedNetworkIdentity identity = identity(1, (byte) 13);
        for (int index = 0; index < 21; index++) {
            UUID player = UUID.randomUUID();
            MariaDbIntegrationSupport.insertPlayer(DATABASE, player, "Shared" + index, now.minusSeconds(60));
            insertToken(player, identity, now.minusSeconds(30));
        }
        UUID joining = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, joining, JOINING_NAME, now.minusSeconds(10));

        NetworkIdentityObservationResult result = store().observeAndInherit(joining, identity, now, false);

        assertTrue(result.evidenceSuppressed());
        assertEquals(21, result.matchedPlayers());
        assertEquals(0, relationshipCount(joining));
    }

    @Test
    void equalityKeyVersionsDoNotCrossMatchEvenWithIdenticalTokenBytes() throws SQLException {
        Instant now = Instant.parse("2026-08-07T16:30:00Z");
        UUID source = UUID.randomUUID();
        UUID joining = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, source, SOURCE_NAME, now.minusSeconds(30));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, joining, JOINING_NAME, now.minusSeconds(10));
        ProtectedNetworkIdentity oldVersion = identity(1, (byte) 18);
        ProtectedNetworkIdentity newVersion = identity(2, (byte) 18);
        insertToken(source, oldVersion, now.minusSeconds(20));

        NetworkIdentityObservationResult result = store().observeAndInherit(joining, newVersion, now, false);

        assertEquals(0, result.matchedPlayers());
        assertEquals(0, relationshipCount(joining));
    }

    @Test
    void duplicateProxyObservationsAreIdempotentForRelationshipAndEvidence() throws Exception {
        Instant now = Instant.parse("2026-08-07T17:00:00Z");
        UUID source = UUID.randomUUID();
        UUID joining = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, source, SOURCE_NAME, now.minusSeconds(60));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, joining, JOINING_NAME, now.minusSeconds(60));
        ProtectedNetworkIdentity identity = identity(1, (byte) 14);
        store().observeAndInherit(source, identity, now.minusSeconds(1), false);

        JdbcNetworkIdentityStore firstStore = store();
        JdbcNetworkIdentityStore secondStore = store();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<NetworkIdentityObservationResult> first = executor.submit(() -> {
                start.await();
                return firstStore.observeAndInherit(joining, identity, now, false);
            });
            Future<NetworkIdentityObservationResult> second = executor.submit(() -> {
                start.await();
                return secondStore.observeAndInherit(joining, identity, now, false);
            });
            start.countDown();
            first.get(20, TimeUnit.SECONDS);
            second.get(20, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        assertEquals(1, relationshipCount(joining));
        assertEquals(1, evidenceCount(source, joining, "SAME_NETWORK"));
    }

    @Test
    void retentionPurgesSensitiveRowsInBatchesButPreservesRelationshipDecisionAcrossRestart() throws SQLException {
        Instant now = Instant.parse("2026-08-07T18:00:00Z");
        Instant old = now.minus(Duration.ofDays(120));
        UUID source = UUID.randomUUID();
        UUID joining = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, source, SOURCE_NAME, now.minus(Duration.ofDays(200)));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, joining, JOINING_NAME, now.minus(Duration.ofDays(200)));
        JdbcNetworkIdentityStore firstStore = store();
        ProtectedNetworkIdentity currentIdentity = identity(1, (byte) 15);
        firstStore.observeAndInherit(source, currentIdentity, now.minusSeconds(2), false);
        firstStore.observeAndInherit(joining, currentIdentity, now.minusSeconds(1), false);
        insertToken(source, identity(1, (byte) 16), old);
        insertOldEvidence(source, joining, old);

        NetworkIdentityRetentionResult firstBatch = firstStore.purgeExpired(now.minus(Duration.ofDays(90)), 1);
        NetworkIdentityRetentionResult secondBatch = firstStore.purgeExpired(now.minus(Duration.ofDays(90)), 10);
        JdbcNetworkIdentityStore restartedStore = store();

        assertEquals(1, firstBatch.identityTokensDeleted());
        assertEquals(1, firstBatch.evidenceRowsDeleted());
        assertEquals(0, secondBatch.totalDeleted());
        assertEquals(1, restartedStore.relationships(joining).size());
        assertEquals(1, tokenCount(source, currentIdentity));
    }

    @Test
    void rawAddressLiteralCannotEnterManualRelationshipAudit() throws SQLException {
        Instant now = Instant.parse("2026-08-07T19:00:00Z");
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, first, "First", now);
        MariaDbIntegrationSupport.insertPlayer(DATABASE, second, "Second", now);

        assertThrows(
                IllegalArgumentException.class,
                () -> store().setRelationship(
                        first,
                        second,
                        AltRelationshipState.CONFIRMED_ALT,
                        actor,
                        now,
                        "Matched raw address 203.0.113.77"
                )
        );
        assertEquals(0, auditCount());
    }

    private JdbcNetworkIdentityStore store() {
        return new JdbcNetworkIdentityStore(dataSource, new ObjectMapper());
    }

    private JdbcNetworkIdentityStore pausedMatchStore(CountDownLatch matched, CountDownLatch resume) {
        return new JdbcNetworkIdentityStore(pausingMatchDataSource(matched, resume), new ObjectMapper());
    }

    private AltInheritanceFixture automaticInheritanceFixture(Instant now, byte token, String caseId)
            throws SQLException {
        UUID actor = UUID.randomUUID();
        UUID source = UUID.randomUUID();
        UUID joining = UUID.randomUUID();
        UUID sourceSanction = UUID.randomUUID();
        MariaDbIntegrationSupport.insertPlayer(DATABASE, actor, "AutoAdmin", now.minusSeconds(90));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, source, SOURCE_NAME, now.minusSeconds(60));
        MariaDbIntegrationSupport.insertPlayer(DATABASE, joining, JOINING_NAME, now.minusSeconds(10));
        MariaDbIntegrationSupport.insertCase(DATABASE, caseId, source, actor, now.minusSeconds(45));
        MariaDbIntegrationSupport.insertSanction(
                DATABASE, sourceSanction, caseId, source, "BAN", ACTIVE_STATUS,
                now.minusSeconds(40), now.plus(Duration.ofDays(2))
        );
        ProtectedNetworkIdentity identity = identity(1, token);
        insertToken(source, identity, now.minusSeconds(30));
        insertCutover(actor, now.minusSeconds(20));
        return new AltInheritanceFixture(source, joining, sourceSanction, identity);
    }

    private NetworkIdentityObservationResult observeAfter(
            CountDownLatch start,
            UUID playerId,
            ProtectedNetworkIdentity identity,
            Instant observedAt
    ) throws Exception {
        start.await();
        return store().observeAndInherit(playerId, identity, observedAt, false);
    }

    private DataSource pausingMatchDataSource(CountDownLatch matched, CountDownLatch resume) {
        return (DataSource) Proxy.newProxyInstance(
                Thread.currentThread().getContextClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object value = invoke(method, dataSource, args);
                    if (GET_CONNECTION_METHOD.equals(method.getName())) {
                        return pausingConnection((Connection) value, matched, resume);
                    }
                    return value;
                }
        );
    }

    private Connection pausingConnection(Connection connection, CountDownLatch matched, CountDownLatch resume) {
        return (Connection) Proxy.newProxyInstance(
                Thread.currentThread().getContextClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    Object value = invoke(method, connection, args);
                    if (isMatchQuery(method, args)) {
                        return pausingStatement((PreparedStatement) value, matched, resume);
                    }
                    return value;
                }
        );
    }

    private static boolean isMatchQuery(Method method, Object[] args) {
        return "prepareStatement".equals(method.getName())
                && args != null
                && args.length > 0
                && args[0] instanceof String sql
                && sql.contains("FROM network_identity_tokens n")
                && sql.contains("JOIN players p");
    }

    private PreparedStatement pausingStatement(
            PreparedStatement statement,
            CountDownLatch matched,
            CountDownLatch resume
    ) {
        return (PreparedStatement) Proxy.newProxyInstance(
                Thread.currentThread().getContextClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    Object value = invoke(method, statement, args);
                    if (EXECUTE_QUERY_METHOD.equals(method.getName())
                            && (args == null || args.length == NO_ARGUMENTS)) {
                        matched.countDown();
                        awaitResume(resume);
                    }
                    return value;
                }
        );
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }

    private static void awaitResume(CountDownLatch resume) throws SQLException {
        try {
            if (!resume.await(10, TimeUnit.SECONDS)) {
                throw new SQLException("Timed out waiting to resume network identity match query");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new SQLException("Interrupted while waiting to resume network identity match query", exception);
        }
    }

    private static ProtectedNetworkIdentity identity(int keyVersion, byte value) {
        byte[] token = new byte[32];
        byte[] encrypted = new byte[32];
        Arrays.fill(token, value);
        Arrays.fill(encrypted, (byte) (value + 1));
        return new ProtectedNetworkIdentity(keyVersion, token, keyVersion, encrypted);
    }

    private void insertToken(UUID playerId, ProtectedNetworkIdentity identity, Instant seenAt) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO network_identity_tokens(
                         token_id, player_id, hmac_key_version, equality_token,
                         encryption_key_version, encrypted_value, first_seen_at, last_seen_at, session_count
                     ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1)
                     """)) {
            statement.setBytes(1, MariaDbIntegrationSupport.uuidBytes(UUID.randomUUID()));
            statement.setBytes(2, MariaDbIntegrationSupport.uuidBytes(playerId));
            statement.setInt(3, identity.equalityKeyVersion());
            statement.setBytes(4, identity.equalityToken());
            statement.setInt(5, identity.encryptionKeyVersion());
            statement.setBytes(6, identity.encryptedValue());
            statement.setTimestamp(7, Timestamp.from(seenAt));
            statement.setTimestamp(8, Timestamp.from(seenAt));
            statement.executeUpdate();
        }
    }

    private void insertCutover(UUID actorId, Instant authorizedAt) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO cutover_records(
                         cutover_id, assessment_json, blockers_json, founder_override_used,
                         authorized_by, authorized_at
                     ) VALUES (?, '{}', '[]', FALSE, ?, ?)
                     """)) {
            statement.setBytes(1, MariaDbIntegrationSupport.uuidBytes(UUID.randomUUID()));
            statement.setBytes(2, MariaDbIntegrationSupport.uuidBytes(actorId));
            statement.setTimestamp(3, Timestamp.from(authorizedAt));
            statement.executeUpdate();
        }
    }

    private void insertOldEvidence(UUID first, UUID second, Instant observedAt) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO alt_evidence(
                         evidence_id, relationship_id, evidence_type, weight, evidence_json, observed_at
                     ) VALUES (?, ?, 'SAME_NETWORK', 0.2500, '{\"source\":\"TEST_OLD\"}', ?)
                     """)) {
            statement.setBytes(1, MariaDbIntegrationSupport.uuidBytes(UUID.randomUUID()));
            statement.setBytes(2, MariaDbIntegrationSupport.uuidBytes(relationshipId(first, second)));
            statement.setTimestamp(3, Timestamp.from(observedAt));
            statement.executeUpdate();
        }
    }

    private void setCurrentServer(UUID playerId, String serverId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE players SET current_server = ? WHERE player_id = ?")) {
            statement.setString(1, serverId);
            statement.setBytes(2, MariaDbIntegrationSupport.uuidBytes(playerId));
            assertEquals(1, statement.executeUpdate());
        }
    }

    private void clearCurrentServer(UUID playerId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE players SET current_server = NULL WHERE player_id = ?")) {
            statement.setBytes(1, MariaDbIntegrationSupport.uuidBytes(playerId));
            assertEquals(1, statement.executeUpdate());
        }
    }

    private int relationshipCount(UUID playerId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT COUNT(*) FROM alt_relationships
                     WHERE lower_player_id = ? OR upper_player_id = ?
                     """)) {
            byte[] player = MariaDbIntegrationSupport.uuidBytes(playerId);
            statement.setBytes(1, player);
            statement.setBytes(2, player);
            return readCount(statement);
        }
    }

    private AltRelationshipState relationshipState(UUID first, UUID second) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT relationship_state FROM alt_relationships WHERE relationship_id = ?")) {
            statement.setBytes(1, MariaDbIntegrationSupport.uuidBytes(relationshipId(first, second)));
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                return AltRelationshipState.valueOf(result.getString(1));
            }
        }
    }

    private UUID relationshipId(UUID first, UUID second) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT relationship_id FROM alt_relationships
                     WHERE (lower_player_id = ? AND upper_player_id = ?)
                        OR (lower_player_id = ? AND upper_player_id = ?)
                     """)) {
            byte[] firstBytes = MariaDbIntegrationSupport.uuidBytes(first);
            byte[] secondBytes = MariaDbIntegrationSupport.uuidBytes(second);
            statement.setBytes(1, firstBytes);
            statement.setBytes(2, secondBytes);
            statement.setBytes(3, secondBytes);
            statement.setBytes(4, firstBytes);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                ByteBuffer buffer = ByteBuffer.wrap(result.getBytes(1));
                return new UUID(buffer.getLong(), buffer.getLong());
            }
        }
    }

    private int evidenceCount(UUID first, UUID second, String evidenceType) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT COUNT(*) FROM alt_evidence
                     WHERE relationship_id = ? AND evidence_type = ?
                     """)) {
            statement.setBytes(1, MariaDbIntegrationSupport.uuidBytes(relationshipId(first, second)));
            statement.setString(2, evidenceType);
            return readCount(statement);
        }
    }

    private int inheritedSanctionCount(UUID targetId, UUID inheritedFrom) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT COUNT(*) FROM sanctions
                     WHERE target_id = ? AND inherited_from = ?
                     """)) {
            statement.setBytes(1, MariaDbIntegrationSupport.uuidBytes(targetId));
            statement.setBytes(2, MariaDbIntegrationSupport.uuidBytes(inheritedFrom));
            return readCount(statement);
        }
    }

    private Instant inheritedExpiration(UUID targetId, UUID inheritedFrom) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT expiration_at FROM sanctions WHERE target_id = ? AND inherited_from = ?")) {
            statement.setBytes(1, MariaDbIntegrationSupport.uuidBytes(targetId));
            statement.setBytes(2, MariaDbIntegrationSupport.uuidBytes(inheritedFrom));
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getTimestamp(1).toInstant();
            }
        }
    }

    private int tokenCount(UUID playerId, ProtectedNetworkIdentity identity) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT COUNT(*) FROM network_identity_tokens
                     WHERE player_id = ? AND hmac_key_version = ? AND equality_token = ?
                     """)) {
            statement.setBytes(1, MariaDbIntegrationSupport.uuidBytes(playerId));
            statement.setInt(2, identity.equalityKeyVersion());
            statement.setBytes(3, identity.equalityToken());
            return readCount(statement);
        }
    }

    private int auditCount() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM audit_events WHERE event_type = 'ALT_RELATIONSHIP_CHANGED'")) {
            return readCount(statement);
        }
    }

    private static int readCount(PreparedStatement statement) throws SQLException {
        try (ResultSet result = statement.executeQuery()) {
            assertTrue(result.next());
            return result.getInt(1);
        }
    }

    private void clearFixtures() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             java.sql.Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM staff_alerts");
            statement.executeUpdate("DELETE FROM discord_minecraft_links");
            statement.executeUpdate("DELETE FROM moderation_subject_main_accounts");
            statement.executeUpdate("DELETE FROM moderation_subject_minecraft_identities");
            statement.executeUpdate("DELETE FROM moderation_subject_discord_identities");
            statement.executeUpdate("DELETE FROM moderation_subjects");
            statement.executeUpdate("DELETE FROM cutover_records");
            statement.executeUpdate("DELETE FROM discord_outbox");
            statement.executeUpdate("DELETE FROM network_outbox");
            statement.executeUpdate("DELETE FROM sanction_events");
            statement.executeUpdate("UPDATE sanctions SET inherited_from = NULL WHERE inherited_from IS NOT NULL");
            statement.executeUpdate("DELETE FROM sanctions");
            statement.executeUpdate("DELETE FROM audit_events");
            statement.executeUpdate("DELETE FROM alt_evidence");
            statement.executeUpdate("DELETE FROM alt_relationships");
            statement.executeUpdate("DELETE FROM network_identity_tokens");
            statement.executeUpdate("DELETE FROM cases");
            statement.executeUpdate("DELETE FROM player_names");
            statement.executeUpdate("DELETE FROM players");
        }
    }

    private record AltInheritanceFixture(
            UUID source,
            UUID joining,
            UUID sourceSanction,
            ProtectedNetworkIdentity identity
    ) {
    }

    private record VerifiedPair(
            UUID reviewer,
            UUID source,
            UUID alt,
            UUID sanction,
            JdbcDiscordModerationPersistenceStore accounts,
            DiscordUserId discord,
            long sourceRevision,
            long altRevision
    ) {
    }

    private record OutboxKeys(Set<String> network, Set<String> discord) {
    }

    private static HikariDataSource dataSource() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(DATABASE.getJdbcUrl().replace("jdbc:mysql:", "jdbc:mariadb:"));
        config.setUsername(DATABASE.getUsername());
        config.setPassword(DATABASE.getPassword());
        config.setMaximumPoolSize(8);
        config.setConnectionTimeout(5_000);
        return new HikariDataSource(config);
    }
}
