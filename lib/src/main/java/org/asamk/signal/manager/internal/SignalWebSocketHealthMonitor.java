package org.asamk.signal.manager.internal;

import org.jetbrains.annotations.NotNull;
import org.signal.core.util.SleepTimer;
import org.signal.network.util.Preconditions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.signalservice.api.websocket.HealthMonitor;
import org.whispersystems.signalservice.api.websocket.SignalWebSocket;
import org.whispersystems.signalservice.api.websocket.WebSocketConnectionState;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import io.reactivex.rxjava3.disposables.Disposable;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;

final class SignalWebSocketHealthMonitor implements HealthMonitor, AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(SignalWebSocketHealthMonitor.class);

    /**
     * This is the amount of time in between sent keep alives. Must be greater than [KEEP_ALIVE_TIMEOUT]
     */
    private static final long KEEP_ALIVE_SEND_CADENCE = TimeUnit.SECONDS.toMillis(30);

    /**
     * This is the amount of time we will wait for a response to the keep alive before we consider the websockets dead.
     * It is required that this value be less than [KEEP_ALIVE_SEND_CADENCE]
     */
    private static final long KEEP_ALIVE_TIMEOUT = TimeUnit.SECONDS.toMillis(20);

    private final SleepTimer sleepTimer;
    private final Function0<Unit> keepAliveChangeListener = () -> {
        updateKeepAliveSenderStatus();
        return Unit.INSTANCE;
    };
    private SignalWebSocket webSocket;
    private Disposable stateSubscription;
    private KeepAliveSender keepAliveSender;
    private boolean closed;
    private volatile long lastKeepAliveReceived;

    public SignalWebSocketHealthMonitor(SleepTimer sleepTimer) {
        this.sleepTimer = sleepTimer;
    }

    synchronized void monitor(SignalWebSocket webSocket) {
        Preconditions.checkNotNull(webSocket);
        Preconditions.checkArgument(this.webSocket == null && !closed, "monitor can only be called once");

        this.webSocket = webSocket;
        webSocket.addKeepAliveChangeListener(keepAliveChangeListener);
        stateSubscription = webSocket.getState()
                .distinctUntilChanged()
                .subscribe(state -> updateKeepAliveSenderStatus());
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            updateKeepAliveSenderStatus();
        }
        if (stateSubscription != null) {
            stateSubscription.dispose();
            webSocket.removeKeepAliveChangeListener(keepAliveChangeListener);
        }
    }

    @Override
    public void onKeepAliveResponse(long sentTimestamp, boolean isIdentifiedWebSocket) {
        lastKeepAliveReceived = System.currentTimeMillis();
    }

    @Override
    public void onMessageError(int status, boolean isIdentifiedWebSocket) {
    }

    private synchronized void updateKeepAliveSenderStatus() {
        // Token and state notifications can race. Always use the current socket state.
        final var shouldSend = !closed && sendKeepAlives();
        if (keepAliveSender == null && shouldSend) {
            lastKeepAliveReceived = System.currentTimeMillis();
            keepAliveSender = new KeepAliveSender();
            keepAliveSender.start();
        } else if (keepAliveSender != null && !shouldSend) {
            keepAliveSender.shutdown();
            keepAliveSender = null;
        }
    }

    private boolean sendKeepAlives() {
        return webSocket.getStateSnapshot() == WebSocketConnectionState.CONNECTED && webSocket.hasKeepAliveTokens();
    }

    @Override
    public void onReceivedAlerts(@NotNull final String[] strings, final boolean b) {
        if (strings.length == 0) {
            return;
        }
        logger.info("Received alerts: {}", String.join(", ", strings));
    }

    @Override
    public void onServerTimestamp(final long serverTimestamp, final boolean isIdentifiedWebsocket) {
        final var skew = skewFrom(serverTimestamp);
        if (skew.compareTo(Duration.ofDays(1)) > 0) {
            logger.warn("Local clock is off from the server by {}, which exceeds the allowed limit..", skew);
        }
    }

    private Duration skewFrom(long serverTime) {
        return Duration.ofMillis(Math.abs(System.currentTimeMillis() - serverTime));
    }

    /**
     * Sends periodic heartbeats/keep-alives over the WebSocket to prevent connection timeouts. If
     * the WebSocket fails to get a return heartbeat after [KEEP_ALIVE_TIMEOUT] seconds, it is forced to be recreated.
     */
    private final class KeepAliveSender extends Thread {

        private volatile boolean shouldKeepRunning = true;

        @Override
        public void run() {
            logger.debug("[KeepAliveSender({})] started", this.threadId());
            var keepAliveSendTime = System.currentTimeMillis();
            // Only the monitor retires a sender. A token can be re-added before its removal callback runs.
            while (shouldKeepRunning) {
                try {
                    final var nextKeepAliveSendTime = keepAliveSendTime + KEEP_ALIVE_SEND_CADENCE;
                    sleepUntil(nextKeepAliveSendTime);

                    if (shouldKeepRunning && sendKeepAlives()) {
                        keepAliveSendTime = System.currentTimeMillis();
                        webSocket.sendKeepAlive();
                    }

                    final var responseRequiredTime = keepAliveSendTime + KEEP_ALIVE_TIMEOUT;
                    sleepUntil(responseRequiredTime);

                    if (shouldKeepRunning && sendKeepAlives()) {
                        if (lastKeepAliveReceived < keepAliveSendTime) {
                            logger.debug("Missed keep alive, last: {} needed by: {}",
                                    lastKeepAliveReceived,
                                    responseRequiredTime);
                            webSocket.forceNewWebSocket();
                        }
                    }
                } catch (Throwable e) {
                    logger.warn("Keep alive sender failed", e);
                }
            }
            logger.debug("[KeepAliveSender({})] ended", threadId());
        }

        void sleepUntil(long timeMillis) {
            while (shouldKeepRunning && System.currentTimeMillis() < timeMillis) {
                final var waitTime = timeMillis - System.currentTimeMillis();
                if (waitTime > 0) {
                    try {
                        sleepTimer.sleep(waitTime);
                    } catch (InterruptedException e) {
                        if (shouldKeepRunning) {
                            logger.warn("WebSocket health monitor interrupted", e);
                        }
                    }
                }
            }
        }

        void shutdown() {
            shouldKeepRunning = false;
            interrupt();
        }
    }
}

