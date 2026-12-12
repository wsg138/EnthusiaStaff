package net.enthusia.staff.paper.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.stream.Stream;
import net.enthusia.staff.domain.application.AccountLinkCodeException;
import net.enthusia.staff.domain.application.DiscordSrvMigrationService.MirrorResult;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.junit.jupiter.api.Test;

class AccountLinkCodeMessageTest {
    @Test
    void expiredAndInvalidCodesHaveDistinctMessages() {
        assertEquals(
                "That link code is invalid.",
                AccountLinkCommand.linkCodeFailureMessage(AccountLinkCodeException.Reason.INVALID)
        );
        assertEquals(
                "That link code has expired. Request a new link code and try again.",
                AccountLinkCommand.linkCodeFailureMessage(AccountLinkCodeException.Reason.EXPIRED)
        );
    }

    @Test
    void replacedAndConsumedCodesHaveActionableMessages() {
        assertEquals(
                "That link code was replaced by a newer code. Use the newest link code.",
                AccountLinkCommand.linkCodeFailureMessage(AccountLinkCodeException.Reason.REPLACED)
        );
        assertEquals(
                "That link code was already used. Request a new link code if you still need to link.",
                AccountLinkCommand.linkCodeFailureMessage(AccountLinkCodeException.Reason.ALREADY_USED)
        );
    }

    @Test
    void malformedInputIsRejectedBeforeAccountLinkServiceInvocation() {
        assertFalse(AccountLinkCommand.validLinkCodeInput(null));
        assertFalse(AccountLinkCommand.validLinkCodeInput("   "));
        assertFalse(AccountLinkCommand.validLinkCodeInput("A".repeat(33)));
        assertTrue(AccountLinkCommand.validLinkCodeInput(" ABCD2345 "));
    }
    @Test
    void confirmationShowsTheCurrentPlayerAndAStyledWebsiteLink() {
        Component message = AccountLinkCommand.linkSuccessMessage("FixtureAlt", MirrorResult.UPDATED);
        assertEquals(
                "Enthusia Account\nLinked: FixtureAlt\nView linked accounts: enthusia.info/account",
                plainText(message)
        );
        assertTrue(contents(message).anyMatch(c ->
                ClickEvent.openUrl("https://enthusia.info/account.html").equals(c.clickEvent())));
        assertTrue(contents(message).anyMatch(c -> NamedTextColor.GREEN.equals(c.color())));
    }

    @Test
    void legacySyncWarningsDoNotHideTheConfirmedLink() {
        String message = plainText(AccountLinkCommand.linkSuccessMessage("FixtureAlt", MirrorResult.UNAVAILABLE));
        assertTrue(message.startsWith("Enthusia Account\nLinked: FixtureAlt\n"));
        assertTrue(message.endsWith("the authoritative change is saved."));
        assertFalse(plainText(AccountLinkCommand.linkSuccessMessage("FixtureAlt", MirrorResult.UNCHANGED))
                .contains("DiscordSRV"));
    }

    private static String plainText(Component message) {
        return contents(message)
                .filter(TextComponent.class::isInstance)
                .map(TextComponent.class::cast)
                .map(TextComponent::content)
                .collect(java.util.stream.Collectors.joining());
    }

    private static Stream<Component> contents(Component component) {
        return Stream.concat(Stream.of(component), component.children().stream().flatMap(AccountLinkCodeMessageTest::contents));
    }
}
