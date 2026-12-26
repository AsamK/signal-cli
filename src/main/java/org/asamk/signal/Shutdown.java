package org.asamk.signal;

import org.asamk.signal.commands.exceptions.CommandException;
import org.asamk.signal.commands.exceptions.UnexpectedErrorException;
import org.asamk.signal.manager.api.ListenerRegistration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import sun.misc.Signal;

public class Shutdown {

    private static final Logger logger = LoggerFactory.getLogger(Shutdown.class);
    private static final CompletableFuture<Object> shutdown = new CompletableFuture<>();
    private static final CompletableFuture<Void> shutdownComplete = new CompletableFuture<>();
    private static final List<Runnable> shutdownListeners = new ArrayList<>();
    private static boolean initialized = false;

    static {
        shutdown.thenRun(Shutdown::runShutdownListeners);
    }

    public static void installHandler() {
        if (initialized) {
            return;
        }
        initialized = true;
        Thread.setDefaultUncaughtExceptionHandler((thread, exception) -> {
            logger.error("Uncaught exception in thread {}; shutting down", thread.getName(), exception);
            triggerShutdown(new UnexpectedErrorException(
                    "Uncaught exception in background thread " + thread.getName(), exception));
        });
        Signal.handle(new Signal("INT"), Shutdown::handleSignal);
        Signal.handle(new Signal("TERM"), Shutdown::handleSignal);
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(() -> {
            logger.debug("JVM is shutting down");
            if (!shutdown.isDone()) {
                triggerShutdown();
            }

            try {
                logger.debug("Waiting for app to shut down");
                shutdownComplete.get();
                logger.debug("Exiting");
            } catch (InterruptedException | ExecutionException e) {
                throw new RuntimeException(e);
            }
        }));
    }

    public static void triggerShutdown() {
        logger.debug("Triggering shutdown.");
        shutdown.complete(null);
    }

    public static void triggerShutdown(CommandException exception) {
        logger.debug("Triggering shutdown with exception.", exception);
        shutdown.complete(exception);
    }

    public static void waitForShutdown() throws InterruptedException, CommandException {
        try {
            final var result = shutdown.get();
            if (result instanceof CommandException e) {
                throw e;
            }
        } catch (ExecutionException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * The action is run once when the shutdown is triggered, or immediately if that has already happened.
     *
     * @return a registration that can be closed to remove the listener, when it's only needed temporarily
     */
    public static ListenerRegistration registerShutdownListener(Runnable action) {
        synchronized (shutdownListeners) {
            if (!shutdown.isDone()) {
                shutdownListeners.add(action);
                return () -> {
                    synchronized (shutdownListeners) {
                        shutdownListeners.remove(action);
                    }
                };
            }
        }
        runShutdownListener(action);
        return () -> {};
    }

    private static void runShutdownListeners() {
        final List<Runnable> listeners;
        synchronized (shutdownListeners) {
            listeners = List.copyOf(shutdownListeners);
            shutdownListeners.clear();
        }
        listeners.forEach(Shutdown::runShutdownListener);
    }

    private static void runShutdownListener(final Runnable action) {
        try {
            action.run();
        } catch (Throwable e) {
            logger.warn("Shutdown listener failed, ignoring", e);
        }
    }

    static void shutdownComplete() {
        shutdownComplete.complete(null);
    }

    private static void handleSignal(Signal signal) {
        logger.info("Received {} signal, shutting down ...", signal);
        triggerShutdown();
    }
}
