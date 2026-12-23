package org.asamk.signal.manager.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.signal.core.util.SleepTimer;
import org.whispersystems.signalservice.api.websocket.SignalWebSocket;
import org.whispersystems.signalservice.api.websocket.WebSocketConnectionState;
import org.whispersystems.signalservice.internal.websocket.WebSocketConnection;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import io.reactivex.rxjava3.core.Observable;
import io.reactivex.rxjava3.subjects.Subject;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class SignalWebSocketHealthMonitorTest {

    private final LinkedBlockingQueue<Thread> sleepingSenders = new LinkedBlockingQueue<>();
    private final SleepTimer timer = millis -> {
        sleepingSenders.add(Thread.currentThread());
        Thread.sleep(millis);
    };

    private static WebSocketConnection newConnection() {
        return (WebSocketConnection) Proxy.newProxyInstance(WebSocketConnection.class.getClassLoader(),
                new Class<?>[]{WebSocketConnection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> "test";
                    case "connect" -> Observable.just(WebSocketConnectionState.CONNECTED);
                    case "isDead" -> false;
                    case "shutdown", "disconnect" -> null;
                    default -> {
                        if (method.isDefault()) {
                            yield InvocationHandler.invokeDefault(proxy, method, args);
                        }
                        throw new AssertionError(method);
                    }
                });
    }

    private final SignalWebSocket socket = new SignalWebSocket.AuthenticatedWebSocket(
            SignalWebSocketHealthMonitorTest::newConnection, () -> true, timer, 30_000);

    private Thread awaitSender() throws InterruptedException {
        final var sender = sleepingSenders.poll(5, TimeUnit.SECONDS);
        assertNotNull(sender);
        return sender;
    }

    @Test
    void closeStopsSleepingSenderEvenWhenTheSocketStillHasKeepAliveTokens() throws Exception {
        try {
            final Thread thread;
            try (final var monitor = new SignalWebSocketHealthMonitor(timer)) {
                monitor.monitor(socket);
                socket.registerKeepAliveToken("test");
                thread = awaitSender();
                monitor.close();
                monitor.onKeepAliveResponse(System.currentTimeMillis(), true);
            }
            assertTrue(thread.join(Duration.ofSeconds(5)));
            assertFalse(((Subject<?>) socket.getState()).hasObservers());
            socket.removeKeepAliveToken("test");
            socket.registerKeepAliveToken("late");
            assertNull(sleepingSenders.poll(200, TimeUnit.MILLISECONDS));
        } finally {
            socket.disconnect();
        }
    }

    @Test
    void reconnectStartsANewSenderAndRemovingTheLastTokenStopsIt() throws Exception {
        try (final var monitor = new SignalWebSocketHealthMonitor(timer)) {
            monitor.monitor(socket);
            socket.registerKeepAliveToken("test");
            final var first = awaitSender();
            socket.disconnect();
            assertTrue(first.join(Duration.ofSeconds(5)));

            socket.connect();
            final var second = awaitSender();
            assertNotSame(first, second);
            socket.removeKeepAliveToken("test");
            assertTrue(second.join(Duration.ofSeconds(5)));
        } finally {
            socket.disconnect();
        }
    }
}
