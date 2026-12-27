package org.asamk.signal.commands;

import net.sourceforge.argparse4j.ArgumentParsers;
import net.sourceforge.argparse4j.DefaultSettings;
import net.sourceforge.argparse4j.inf.ArgumentParserException;

import org.asamk.signal.commands.exceptions.UserErrorException;
import org.asamk.signal.manager.Manager;
import org.asamk.signal.manager.api.SendMessageResults;
import org.asamk.signal.output.JsonWriter;
import org.asamk.signal.testutil.ManagerMock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SendPollVoteCommandTest {

    private static final String AUTHOR = "00000000-0000-4000-8000-000000000001";
    private static final long TIMESTAMP = 1700000000000L;

    private final SendPollVoteCommand command = new SendPollVoteCommand();
    private final JsonWriter writer = ignored -> {};
    private final List<List<?>> votes = new ArrayList<>();

    @Test
    void cliTreatsOmittedOptionsLikeAnEmptySelection() throws Exception {
        cli();
        cli("-o");
        assertEquals(List.of(List.of(), List.of()), votes);
    }

    @Test
    void jsonRpcTreatsOmittedOptionsLikeAnEmptySelection() throws Exception {
        jsonRpc(Map.of());
        jsonRpc(Map.of("option", List.of()));
        assertEquals(List.of(List.of(), List.of()), votes);
    }

    @Test
    void cliPreservesSelectedIndexes() throws Exception {
        cli("--option", "2", "0");
        assertEquals(List.of(List.of(2, 0)), votes);
    }

    @Test
    void jsonRpcPreservesSelectedIndexes() throws Exception {
        jsonRpc(Map.of("option", 1));
        jsonRpc(Map.of("option", List.of(2, 0)));
        jsonRpc(Map.of("options", List.of(1, 2)));
        assertEquals(List.of(List.of(1), List.of(2, 0), List.of(1, 2)), votes);
    }

    @ParameterizedTest
    @ValueSource(strings = {"option", "options"})
    void jsonRpcRejectsExplicitNullInsteadOfWithdrawing(final String key) {
        assertThrows(UserErrorException.class, () -> jsonRpc(Collections.singletonMap(key, null)));
        assertTrue(votes.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-an-index", "2147483648"})
    void cliRejectsInvalidIndexesBeforeSending(final String invalid) {
        assertThrows(ArgumentParserException.class, () -> cli("-o", "1", invalid));
        assertTrue(votes.isEmpty());
    }

    private void cli(final String... options) throws Exception {
        final var parser = ArgumentParsers.newFor("signal-cli", DefaultSettings.VERSION_0_9_0_DEFAULT_SETTINGS)
                .includeArgumentNamesAsKeysInResult(true)
                .build();
        command.attachToSubparser(parser.addSubparsers().addParser(command.getName()));
        final var args = new ArrayList<>(List.of(command.getName(), "--note-to-self", "--poll-author", AUTHOR,
                "--poll-timestamp", Long.toString(TIMESTAMP), "--vote-count", "2"));
        args.addAll(List.of(options));
        command.handleCommand(parser.parseArgs(args.toArray(String[]::new)), manager(), writer);
    }

    private void jsonRpc(final Map<String, Object> options) throws Exception {
        final var request = new HashMap<>(options);
        request.put("noteToSelf", true);
        request.put("pollAuthor", AUTHOR);
        request.put("pollTimestamp", TIMESTAMP);
        request.put("voteCount", 2);
        command.handleCommand(request, manager(), writer);
    }

    private Manager manager() {
        final var delegate = ManagerMock.create(null);
        return (Manager) Proxy.newProxyInstance(Manager.class.getClassLoader(),
                new Class<?>[]{Manager.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("sendPollVoteMessage")) {
                        votes.add((List<?>) args[2]);
                        return new SendMessageResults(1L, Map.of());
                    }
                    return method.invoke(delegate, args);
                });
    }
}
