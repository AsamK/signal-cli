package org.asamk.signal.manager.internal;

import org.asamk.signal.manager.api.ServiceEnvironment;
import org.asamk.signal.manager.config.ServiceConfig;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.whispersystems.signalservice.api.websocket.WebSocketUnavailableException;
import org.whispersystems.signalservice.internal.push.PushServiceSocket;

import java.security.Security;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(30)
class SignalDependenciesTest {

    @Test
    void closedDependenciesPreventReconnectEvenThroughAnExistingSocket() {
        final var config = ServiceConfig.getServiceEnvironmentConfig(ServiceEnvironment.STAGING, "test");
        final var dependencies = new SignalDependencies(config, "test", null, null, 0, null, null);
        final var authenticated = dependencies.getAuthenticatedSignalWebSocket();
        final var unauthenticated = dependencies.getUnauthenticatedSignalWebSocket();
        dependencies.close();
        dependencies.resetAfterAddressChange();
        dependencies.close();

        assertThrows(WebSocketUnavailableException.class, authenticated::connect);
        assertThrows(WebSocketUnavailableException.class, unauthenticated::connect);
        assertThrows(IllegalStateException.class, dependencies::getLibSignalNetwork);
    }

    @Test
    void resetDetachesTheOldPushSocketBeforeClosingIt() throws Exception {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        final var config = ServiceConfig.getServiceEnvironmentConfig(ServiceEnvironment.STAGING, "test");
        final var closing = new CompletableFuture<Void>();
        final var resume = new CompletableFuture<Void>();
        final var closes = new AtomicInteger();
        final var oldSocket = new PushServiceSocket(config.signalServiceConfiguration(), null, "test", false) {
            @Override
            public void close() {
                if (closes.incrementAndGet() == 1) {
                    closing.complete(null);
                    resume.orTimeout(10, TimeUnit.SECONDS).join();
                }
                super.close();
            }
        };

        try (final var dependencies = new SignalDependencies(config, "test", null, null, 0, null, null)) {
            final var field = SignalDependencies.class.getDeclaredField("pushServiceSocket");
            field.setAccessible(true);
            field.set(dependencies, oldSocket);
            final var callingApi = dependencies.getCallingApi();
            final var reset = CompletableFuture.runAsync(dependencies::resetAfterAddressChange);
            try {
                closing.get(5, TimeUnit.SECONDS);
                assertNotSame(oldSocket, dependencies.getPushServiceSocket());
                assertNotSame(callingApi, dependencies.getCallingApi());
                dependencies.close();
            } finally {
                resume.complete(null);
                reset.get(5, TimeUnit.SECONDS);
            }

            dependencies.resetAfterAddressChange();
            assertEquals(1, closes.get());
            assertThrows(IllegalStateException.class, dependencies::getPushServiceSocket);
            assertThrows(IllegalStateException.class, dependencies::getCallingApi);
        }
    }

    @Test
    void accountsShareTheLibSignalNetwork() {
        final var config = ServiceConfig.getServiceEnvironmentConfig(ServiceEnvironment.STAGING, "test");
        try (
                final var first = new SignalDependencies(config, "test", null, null, 0, null, null);
                final var second = new SignalDependencies(config, "test", null, null, 0, null, null)
        ) {
            assertSame(first.getLibSignalNetwork(), second.getLibSignalNetwork());
        }
    }
}
