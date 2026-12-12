package net.enthusia.staff.paper.command;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import net.enthusia.staff.domain.auth.Actor;

/** Refreshes Bukkit-owned permissions on the entity scheduler, with a strictly bounded worker wait. */
final class StaffUnlinkActorRefresh {
    private StaffUnlinkActorRefresh() {
    }

    static Actor await(Scheduler scheduler, Supplier<Actor> resolve, Duration timeout) {
        CompletableFuture<Actor> answer = new CompletableFuture<>();
        try {
            if (!scheduler.enqueue(() -> complete(answer, resolve), () -> answer.complete(null))) {
                return null;
            }
            return answer.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException | RuntimeException unavailable) {
            return null;
        } finally {
            // Do not evaluate a callback that was queued but could not run before the deadline.
            answer.complete(null);
        }
    }

    private static void complete(CompletableFuture<Actor> answer, Supplier<Actor> resolve) {
        if (!answer.isDone()) {
            try {
                answer.complete(resolve.get());
            } catch (RuntimeException failure) {
                answer.completeExceptionally(failure);
            }
        }
    }

    @FunctionalInterface
    interface Scheduler {
        boolean enqueue(Runnable refresh, Runnable retired);
    }
}
