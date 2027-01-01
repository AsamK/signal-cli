package org.asamk.signal.manager.internal;

import org.asamk.signal.manager.Settings;
import org.asamk.signal.manager.api.ServiceEnvironment;
import org.asamk.signal.manager.config.ServiceConfig;
import org.asamk.signal.manager.helper.AccountFileUpdater;
import org.asamk.signal.manager.helper.Context;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.util.KeyUtils;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.signal.core.models.AccountEntropyPool;
import org.signal.core.models.ServiceId.ACI;
import org.signal.core.models.ServiceId.PNI;
import org.signal.network.config.SignalProxy;
import org.signal.network.exceptions.NonSuccessfulResponseCodeException;
import org.signal.network.websocket.WebSocketRequestMessage;
import org.signal.network.websocket.WebsocketResponse;
import org.whispersystems.signalservice.api.push.ServiceIdType;
import org.whispersystems.signalservice.api.push.exceptions.AuthorizationFailedException;
import org.whispersystems.signalservice.api.websocket.SignalWebSocket;
import org.whispersystems.signalservice.api.websocket.WebSocketConnectionState;
import org.whispersystems.signalservice.internal.websocket.WebSocketConnection;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.security.Security;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.subjects.BehaviorSubject;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class LinkedDeviceAttributesTest {

    private static final String ATTRIBUTES = "PUT /v1/accounts/attributes";
    private static final String CAPABILITIES = "PUT /v1/devices/capabilities";
    private static final String TYPED_REQUEST = "typed libsignal request";

    @TempDir
    Path directory;

    private SignalAccount account;
    private ManagerImpl manager;
    private Context context;
    private final FakeServer server = new FakeServer();

    @AfterEach
    void tearDown() {
        if (manager != null) {
            manager.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void linkedDeviceOnlySendsItsCapabilities(final boolean hasNumber) throws Exception {
        createManager(2, hasNumber);

        context.getAccountHelper().updateAccountAttributes();

        assertEquals(List.of(CAPABILITIES), server.requests);
        assertFalse(server.bodies.getFirst().contains("registrationLock"));
        assertTrue(server.bodies.getFirst().contains("\"storage\""));
    }

    @Test
    void primaryDeviceSendsAllAttributes() throws Exception {
        createManager(1, true);

        context.getAccountHelper().updateAccountAttributes();

        assertEquals(List.of(ATTRIBUTES), server.requests);
    }

    @Test
    void linkedDeviceSendsItsNewNameByItself() throws Exception {
        createManager(2, true);
        final var oldName = account.getAccountAttributes(null).getName();

        assertThrows(IllegalStateException.class, () -> manager.updateAccountAttributes("new name", null, null, null));

        assertEquals(List.of(TYPED_REQUEST), server.requests);
        assertEquals(oldName, account.getAccountAttributes(null).getName());
    }

    @Test
    void linkedDeviceSendsTheDiscoverabilityByItself() throws Exception {
        createManager(2, true);

        assertThrows(IllegalStateException.class, () -> manager.updateAccountAttributes(null, null, false, null));

        assertEquals(List.of(TYPED_REQUEST), server.requests);
        assertTrue(account.isDiscoverableByPhoneNumber());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void unlinkedDeviceIsRecognized(final int deviceId) throws Exception {
        createManager(deviceId, true);
        server.status = 401;

        assertThrows(AuthorizationFailedException.class, () -> context.getAccountHelper().updateAccountAttributes());
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 413, 422, 429, 499, 500, 508})
    void bothDeviceTypesReportTheSameErrors(final int status) throws Exception {
        server.status = status;
        createManager(1, true);
        final var primary = assertThrows(IOException.class,
                () -> context.getAccountHelper().updateAccountAttributes());
        manager.close();
        createManager(2, true);
        final var linked = assertThrows(IOException.class, () -> context.getAccountHelper().updateAccountAttributes());

        assertEquals(List.of(ATTRIBUTES, CAPABILITIES), server.requests);
        assertEquals(primary.getClass(), linked.getClass());
        if (primary instanceof NonSuccessfulResponseCodeException e) {
            assertEquals(e.code, ((NonSuccessfulResponseCodeException) linked).code);
        }
    }

    @Test
    void removedLinkedDeviceIsRecognized() throws Exception {
        createManager(2, true);
        server.rejectConnection = true;

        assertThrows(AuthorizationFailedException.class, () -> manager.checkAccountState());

        assertFalse(account.isRegistered());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void registerRefusesALinkedDevice(final int deviceId) throws Exception {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        createAccount(deviceId, true);
        account.setRegistered(false);
        // Nothing listens on this proxy, so this can't reach the server if it isn't refused
        final var noConnection = ServiceConfig.getServiceEnvironmentConfig(ServiceEnvironment.STAGING,
                "signal-cli-test",
                Optional.of(new SignalProxy("127.0.0.1", 1)));
        try (final var registrationManager = new RegistrationManagerImpl(account,
                PathConfig.createDefault(directory.toFile()),
                noConnection,
                "signal-cli-test",
                null,
                null)) {
            final var e = assertThrows(IOException.class, () -> registrationManager.register(false, null, false));

            assertTrue(e.getMessage().contains("linked device"), e.getMessage());
            assertFalse(account.isRegistered());
        }
    }

    private void createAccount(final int deviceId, final boolean hasNumber) throws Exception {
        account = SignalAccount.createLinkedAccount(directory.toFile(),
                "account-" + deviceId,
                ServiceEnvironment.STAGING,
                Settings.DEFAULT);
        account.setProvisioningData(hasNumber ? "+12025550123" : null,
                ACI.parseOrThrow("11111111-1111-4111-8111-111111111111"),
                hasNumber ? PNI.from(UUID.randomUUID()) : null,
                "test-password",
                new byte[]{1},
                KeyUtils.generateIdentityKeyPair(),
                hasNumber ? KeyUtils.generateIdentityKeyPair() : null,
                KeyUtils.createProfileKey(),
                AccountEntropyPool.Companion.generate(),
                hasNumber ? null : new byte[32],
                null);
        if (deviceId == 0) {
            // Linking was interrupted
            return;
        }
        account.finishLinking(deviceId,
                KeyUtils.generatePreKeysForType(account.getAccountData(ServiceIdType.ACI)),
                hasNumber ? KeyUtils.generatePreKeysForType(account.getAccountData(ServiceIdType.PNI)) : null);
    }

    private void createManager(final int deviceId, final boolean hasNumber) throws Exception {
        createAccount(deviceId, hasNumber);
        manager = new ManagerImpl(account, PathConfig.createDefault(directory.toFile()), new AccountFileUpdater() {
            @Override
            public void updateAccountIdentifiers(final String number, final ACI aci) {
            }

            @Override
            public void removeAccount() {
            }
        }, ServiceConfig.getServiceEnvironmentConfig(ServiceEnvironment.STAGING, "signal-cli-test"), "signal-cli-test");

        final var contextField = ManagerImpl.class.getDeclaredField("context");
        contextField.setAccessible(true);
        context = (Context) contextField.get(manager);

        // Replace the connection, so nothing is sent to the server
        final var webSocket = new SignalWebSocket.AuthenticatedWebSocket(server::connection, () -> true, millis -> {
        }, 1000);
        webSocket.connect();
        final var webSocketField = SignalDependencies.class.getDeclaredField("authenticatedSignalWebSocket");
        webSocketField.setAccessible(true);
        webSocketField.set(context.getDependencies(), webSocket);
    }

    /** Answers every request with the given status and remembers it. */
    private static class FakeServer implements InvocationHandler {

        final List<String> requests = new CopyOnWriteArrayList<>();
        final List<String> bodies = new CopyOnWriteArrayList<>();
        volatile int status = 200;
        volatile boolean rejectConnection;

        WebSocketConnection connection() {
            return (WebSocketConnection) Proxy.newProxyInstance(WebSocketConnection.class.getClassLoader(),
                    new Class<?>[]{WebSocketConnection.class},
                    this);
        }

        @Override
        public Object invoke(final Object proxy, final Method method, final Object[] args) throws Throwable {
            // The Kotlin names of some methods can't be written in Java, so this isn't a normal implementation
            if (method.getName().startsWith("sendRequestSuspend")) {
                return respond((WebSocketRequestMessage) args[0]);
            }
            if (method.getName().equals("runWithChatConnection")) {
                requests.add(TYPED_REQUEST);
                throw new IllegalStateException("No typed requests in this test");
            }
            if (method.isDefault()) {
                return InvocationHandler.invokeDefault(proxy, method, args);
            }
            return switch (method.getName()) {
                case "sendRequest" -> rejectConnection
                        ? Single.error(new NonSuccessfulResponseCodeException(403))
                        : Single.just(respond((WebSocketRequestMessage) args[0]));
                case "connect" -> BehaviorSubject.createDefault(WebSocketConnectionState.CONNECTED);
                case "isDead" -> false;
                case "getName", "toString" -> "fake";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            };
        }

        private WebsocketResponse respond(final WebSocketRequestMessage request) {
            requests.add(request.verb + " " + request.path);
            bodies.add(request.body == null ? "" : request.body.utf8());
            return new WebsocketResponse(status, "", Map.of(), false);
        }
    }
}
