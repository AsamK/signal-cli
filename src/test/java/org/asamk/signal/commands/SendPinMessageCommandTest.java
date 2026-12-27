package org.asamk.signal.commands;

import org.asamk.signal.manager.Manager;
import org.asamk.signal.manager.api.SendMessageResults;
import org.asamk.signal.testutil.ManagerMock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SendPinMessageCommandTest {

    private static final String ACI = "00000000-0000-4000-8000-000000000001";

    @Test
    void jsonRpcPinsForeverByDefault() throws Exception {
        assertPinDuration(Map.of(), -1);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 3600})
    void jsonRpcPreservesExplicitPinDuration(final int duration) throws Exception {
        assertPinDuration(Map.of("pinDuration", duration), duration);
    }

    private void assertPinDuration(final Map<String, Object> options, final int expected) throws Exception {
        final var request = new HashMap<>(options);
        request.put("recipient", ACI);
        request.put("targetAuthor", ACI);
        request.put("targetTimestamp", 1700000000000L);

        final var durations = new ArrayList<Integer>();
        final var delegate = ManagerMock.create(null);
        final var manager = (Manager) Proxy.newProxyInstance(Manager.class.getClassLoader(),
                new Class<?>[]{Manager.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("sendPinMessage")) {
                        durations.add((Integer) args[0]);
                        return new SendMessageResults(1L, Map.of());
                    }
                    return method.invoke(delegate, args);
                });
        new SendPinMessageCommand().handleCommand(request, manager, ignored -> {});
        assertEquals(List.of(expected), durations);
    }
}
