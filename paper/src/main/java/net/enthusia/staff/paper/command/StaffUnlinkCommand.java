package net.enthusia.staff.paper.command;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.enthusia.staff.domain.OperationalMode;
import net.enthusia.staff.domain.application.DiscordSrvMigrationService.MirrorResult;
import net.enthusia.staff.domain.auth.Actor;
import net.enthusia.staff.domain.auth.AuthorizationPolicy;
import net.enthusia.staff.domain.auth.ModerationAction;
import net.enthusia.staff.domain.auth.StaffRank;
import net.enthusia.staff.paper.account.PaperStaffAccountLinkRecovery;
import net.enthusia.staff.paper.auth.PaperActorResolver;
import net.enthusia.staff.paper.presentation.StaffMessageStyle;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Privileged recovery only; ordinary players continue to use /unlink. */
public final class StaffUnlinkCommand implements TabExecutor, Listener {
    public static final String NAME = "staffunlink";
    public static final String MANAGE_PERMISSION = "enthusiastaff.account.manage";
    private static final String COMMAND = "/enthusiastaff:" + NAME;
    private static final String USAGE = "Usage: " + COMMAND + " <Minecraft UUID>";
    private static final String CONFIRM = "CONFIRM";
    private static final Duration REAUTHORIZATION_TIMEOUT = Duration.ofSeconds(1);

    private final JavaPlugin plugin;
    private final Supplier<OperationalMode> authoritativeMode;
    private final Supplier<OperationalMode> writeMode;
    private final AuthorizationPolicy authorization;
    private final Predicate<UUID> online;
    private final Supplier<PaperStaffAccountLinkRecovery> recovery;
    private final ExecutorService workers;
    private final StaffUnlinkConfirmations confirmations;

    public StaffUnlinkCommand(
            JavaPlugin plugin, Clock clock, Supplier<OperationalMode> authoritativeMode,
            Supplier<OperationalMode> writeMode, AuthorizationPolicy authorization,
            Predicate<UUID> online, Supplier<PaperStaffAccountLinkRecovery> recovery, ExecutorService workers
    ) {
        this.plugin = plugin;
        this.authoritativeMode = authoritativeMode;
        this.writeMode = writeMode;
        this.authorization = authorization;
        this.online = online;
        this.recovery = recovery;
        this.workers = workers;
        this.confirmations = new StaffUnlinkConfirmations(clock);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player) || !player.isOnline() || !player.hasPermission(MANAGE_PERMISSION)) {
            sender.sendMessage(StaffMessageStyle.error("Account recovery is available only to authorized in-game staff."));
            return true;
        }
        Actor actor = PaperActorResolver.resolve(player).orElse(null);
        if (!allowed(actor)) {
            player.sendMessage(StaffMessageStyle.error("Account recovery requires active Admin or Founder authority."));
            return true;
        }
        if (!active()) {
            player.sendMessage(StaffMessageStyle.warning("Account recovery is unavailable while authoritative writes are paused."));
            return true;
        }
        dispatch(player, actor, args);
        return true;
    }

    private void dispatch(Player player, Actor actor, String[] args) {
        UUID target = args.length == 0 ? null : exactUuid(args[0]);
        if (target == null) {
            player.sendMessage(StaffMessageStyle.usage(USAGE));
        } else if (args.length == 1) {
            preview(player, actor, target);
        } else if (args.length == 3 && CONFIRM.equals(args[1])) {
            confirm(player, actor, target, exactUuid(args[2]));
        } else {
            player.sendMessage(StaffMessageStyle.usage(USAGE));
        }
    }

    private void confirm(Player player, Actor actor, UUID target, UUID reference) {
        StaffUnlinkConfirmations.Request request =
                reference == null ? null : confirmations.take(actor.id(), player, target, reference);
        if (request == null) {
            player.sendMessage(StaffMessageStyle.error("That confirmation is unavailable. Start a fresh staff unlink preview."));
            return;
        }
        submit(player, request, () -> complete(player, actor, request));
    }

    private void preview(Player player, Actor actor, UUID target) {
        StaffUnlinkConfirmations.Request request = confirmations.begin(actor.id(), player, target);
        if (request == null) {
            player.sendMessage(StaffMessageStyle.warning("Another recovery request is already pending. Wait for it to expire or finish."));
            return;
        }
        submit(player, request, () -> {
            if (!allowed(actor) || !active() || !online.test(actor.id()) || !confirmations.current(request)) {
                finishWith(player, request, "Recovery authority or session changed. No unlink was attempted.");
                return;
            }
            var link = requireRecovery().currentLink(target);
            if (link.isEmpty() || !confirmations.ready(request, link.orElseThrow())) {
                finishWith(player, request, "No current link could be prepared. Start a fresh staff unlink preview.");
                return;
            }
            String confirmCommand = COMMAND + " " + target + " " + CONFIRM + " " + request.reference;
            send(player, StaffMessageStyle.header("Confirm staff account unlink")
                    .append(Component.newline())
                    .append(StaffMessageStyle.info("Minecraft UUID: "))
                    .append(StaffMessageStyle.id(target))
                    .append(Component.newline())
                    .append(StaffMessageStyle.command("Click to fill the confirmation command (45 seconds).")
                            .clickEvent(ClickEvent.suggestCommand(confirmCommand))));
        });
    }

    private void complete(Player player, Actor actor, StaffUnlinkConfirmations.Request request) {
        if (!eligibleForExecution(actor, request)) {
            finishWith(player, request, "Recovery authority or confirmation changed. No unlink was attempted.");
            return;
        }
        Actor refreshed = StaffUnlinkActorRefresh.await(
                (run, retired) -> player.getScheduler().execute(plugin, run, retired, 1L),
                () -> player.isOnline() && player.hasPermission(MANAGE_PERMISSION)
                        ? PaperActorResolver.resolve(player).orElse(null) : null,
                REAUTHORIZATION_TIMEOUT
        );
        if (!sameActor(refreshed, actor) || !eligibleForExecution(refreshed, request)) {
            finishWith(player, request, "Recovery authority or confirmation changed. No unlink was attempted.");
            return;
        }
        try {
            var result = requireRecovery().unlink(refreshed, request.expected(), "paper-staff-unlink:" + request.reference);
            if (!result.changed()) {
                send(player, StaffMessageStyle.info("No new unlink was recorded."));
                return;
            }
            Component feedback = StaffMessageStyle.success("Account link removed and recovery audited.");
            if (result.mirror() != MirrorResult.UPDATED && result.mirror() != MirrorResult.UNCHANGED) {
                feedback = feedback.append(Component.newline()).append(StaffMessageStyle.warning(
                        "The authoritative unlink is saved; the legacy DiscordSRV mirror was not confirmed."));
            }
            send(player, feedback);
        } finally {
            confirmations.finish(request);
        }
    }

    private void submit(Player player, StaffUnlinkConfirmations.Request request, Runnable operation) {
        try {
            workers.execute(() -> {
                try {
                    operation.run();
                } catch (SecurityException denied) {
                    finishWith(player, request, "Recovery authorization was denied.");
                } catch (RuntimeException unverified) {
                    finishWith(player, request, "Could not verify the recovery result. Check link status before retrying.");
                }
            });
        } catch (RejectedExecutionException unavailable) {
            finishWith(player, request, "The recovery queue is unavailable. No unlink was attempted.");
        }
    }

    private boolean eligibleForExecution(Actor actor, StaffUnlinkConfirmations.Request request) {
        return allowed(actor) && active() && online.test(actor.id()) && confirmations.canExecute(request);
    }

    private static boolean sameActor(Actor refreshed, Actor original) {
        return refreshed != null && refreshed.id().equals(original.id());
    }

    private boolean allowed(Actor actor) {
        return actor != null && (actor.rank() == StaffRank.ADMIN || actor.rank() == StaffRank.FOUNDER)
                && authorization.permits(actor, ModerationAction.MANAGE_ACCOUNT_LINKS);
    }

    private boolean active() {
        return authoritativeMode.get() == OperationalMode.ACTIVE && writeMode.get() == OperationalMode.ACTIVE;
    }

    private PaperStaffAccountLinkRecovery requireRecovery() {
        PaperStaffAccountLinkRecovery current = recovery.get();
        if (current == null) {
            throw new IllegalStateException("Staff recovery storage is not ready");
        }
        return current;
    }

    static UUID exactUuid(String input) {
        if (input == null || input.length() != 36) {
            return null;
        }
        try {
            UUID candidate = UUID.fromString(input);
            return candidate.toString().equalsIgnoreCase(input) ? candidate : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private void finishWith(Player player, StaffUnlinkConfirmations.Request request, String message) {
        confirmations.finish(request);
        send(player, StaffMessageStyle.warning(message));
    }

    private void send(Player player, Component message) {
        player.getScheduler().execute(plugin, () -> player.sendMessage(message), null, 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        confirmations.disconnect(player.getUniqueId(), player);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return List.of();
    }
}
