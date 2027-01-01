package org.asamk.signal.manager.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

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

    @Test
    void closeRunsJobsQueuedByTheRunningJob() throws Exception {
        final var finished = new AtomicInteger();
        final var started = new CountDownLatch(1);
        final var executor = new JobExecutor(null);
        executor.enqueueJob(context -> {
            started.countDown();
            sleep();
            executor.enqueueJob(c -> finished.incrementAndGet());
        });
        started.await();

        executor.close();

        assertEquals(1, finished.get());
    }

    /**
     * A job can finish at any moment while the executor is closed: the close must neither miss that and wait forever,
     * nor drop a job that is just being started.
     */
    @Test
    @Timeout(60)
    void closeRunsAllQueuedJobsAndReturns() throws Exception {
        final var end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        final var unfinished = new AtomicInteger();
        final var workers = new ArrayList<Thread>();
        for (var i = 0; i < 12; i++) {
            workers.add(Thread.ofPlatform().daemon().start(() -> {
                final var random = ThreadLocalRandom.current();
                while (System.nanoTime() < end) {
                    final var finished = new AtomicInteger();
                    final var jobDuration = random.nextInt(400);
                    try (final var executor = new JobExecutor(null)) {
                        executor.enqueueJob(context -> {
                            spin(jobDuration);
                            finished.incrementAndGet();
                        });
                        executor.enqueueJob(context -> finished.incrementAndGet());
                        spin(random.nextInt(400));
                    }
                    if (finished.get() != 2) {
                        unfinished.incrementAndGet();
                    }
                }
            }));
        }
        for (final var worker : workers) {
            assertTrue(worker.join(Duration.ofSeconds(20)), "close() didn't return");
        }
        assertEquals(0, unfinished.get());
    }

    private static void spin(final int count) {
        for (var i = 0; i < count; i++) {
            Thread.onSpinWait();
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
