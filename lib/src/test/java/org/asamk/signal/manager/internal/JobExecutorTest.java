package org.asamk.signal.manager.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(10)
class JobExecutorTest {

    @Test
    void runSynchronouslyWaitsForQueuedJobs() {
        final var finished = new CopyOnWriteArrayList<String>();
        try (final var executor = new JobExecutor(null)) {
            executor.enqueueJob(context -> {
                sleep();
                finished.add("queued");
            });

            assertTrue(executor.runSynchronously(context -> {
                sleep();
                finished.add("synchronous");
            }, Duration.ofSeconds(5)));

            assertEquals(List.of("queued", "synchronous"), finished);
        }
    }

    @Test
    void runSynchronouslyReturnsWhenJobFails() {
        try (final var executor = new JobExecutor(null)) {
            assertTrue(executor.runSynchronously(context -> {
                throw new IllegalStateException("failed");
            }, Duration.ofSeconds(5)));
        }
    }

    @Test
    void runSynchronouslyReturnsAfterTimeout() {
        final var release = new CountDownLatch(1);
        try (final var executor = new JobExecutor(null)) {
            assertFalse(executor.runSynchronously(context -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, Duration.ofMillis(50)));
            release.countDown();
        }
    }

    @Test
    void runSynchronouslyReturnsAfterClose() {
        final var executor = new JobExecutor(null);
        executor.close();

        assertFalse(executor.runSynchronously(context -> {}, Duration.ofSeconds(5)));
    }

    private static void sleep() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
