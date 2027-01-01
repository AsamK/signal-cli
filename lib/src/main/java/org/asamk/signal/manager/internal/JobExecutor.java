package org.asamk.signal.manager.internal;

import org.asamk.signal.manager.helper.Context;
import org.asamk.signal.manager.jobs.Job;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class JobExecutor implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(JobExecutor.class);
    private final Context context;
    private final ExecutorService executorService;
    private Job running;
    private final Queue<Job> queue = new ArrayDeque<>();

    public JobExecutor(final Context context) {
        this.context = context;
        this.executorService = Executors.newVirtualThreadPerTaskExecutor();
    }

    public void enqueueJob(Job job) {
        if (executorService.isShutdown()) {
            logger.debug("Not enqueuing {} job, shutting down", job.getClass().getSimpleName());
            return;
        }

        synchronized (queue) {
            logger.trace("Enqueuing {} job", job.getClass().getSimpleName());
            queue.add(job);
        }

        runNextJob();
    }

    /**
     * Enqueues the job and waits until it's finished, must not be called from another job.
     *
     * @return false if the job hasn't finished within the timeout
     */
    public boolean runSynchronously(final Job job, final Duration timeout) {
        if (executorService.isShutdown()) {
            logger.debug("Not running {} job, shutting down", job.getClass().getSimpleName());
            return false;
        }

        final var finished = new CountDownLatch(1);
        enqueueJob(context -> {
            try {
                job.run(context);
            } finally {
                finished.countDown();
            }
        });
        try {
            return finished.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void runNextJob() {
        // Taking a job from the queue and starting it must not be separated, otherwise close() could shut down the
        // executor in between and the job would be lost.
        synchronized (queue) {
            if (running != null) {
                return;
            }
            final var job = queue.poll();
            if (job == null) {
                queue.notifyAll();
                return;
            }
            running = job;
            logger.debug("Running {} job", job.getClass().getSimpleName());
            executorService.execute(() -> {
                try {
                    job.run(context);
                } catch (Throwable e) {
                    logger.warn("Job {} failed", job.getClass().getSimpleName(), e);
                } finally {
                    synchronized (queue) {
                        running = null;
                    }
                    runNextJob();
                }
            });
        }
    }

    @Override
    public void close() {
        synchronized (queue) {
            try {
                // A running job can still queue more jobs
                while (running != null || !queue.isEmpty()) {
                    queue.wait();
                }
            } catch (InterruptedException e) {
                // Makes the executor cancel the running job
                Thread.currentThread().interrupt();
            }
        }
        executorService.close();
    }
}
