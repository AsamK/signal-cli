package org.asamk.signal.commands;

import net.sourceforge.argparse4j.ArgumentParsers;
import net.sourceforge.argparse4j.DefaultSettings;
import net.sourceforge.argparse4j.inf.ArgumentParserException;

import org.asamk.signal.commands.exceptions.UserErrorException;
import org.asamk.signal.manager.Manager;
import org.asamk.signal.manager.api.InvalidStickerException;
import org.asamk.signal.manager.api.StickerPackId;
import org.asamk.signal.output.JsonWriter;
import org.asamk.signal.testutil.ManagerMock;
import org.asamk.signal.util.Hex;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RemoveStickerPackCommandTest {

    private static final String PACK_1 = "00abac3bc18d7f599bff2325dc306d43";
    private static final String PACK_2 = "11abac3bc18d7f599bff2325dc306d43";
    private static final String UNKNOWN_PACK = "22abac3bc18d7f599bff2325dc306d43";

    private final RemoveStickerPackCommand command = new RemoveStickerPackCommand();
    private final JsonWriter writer = ignored -> {};
    private final List<String> removed = new ArrayList<>();

    @Test
    void cliRemovesAllGivenPacks() throws Exception {
        cli("--pack-id", PACK_1, PACK_2);
        assertEquals(List.of(PACK_1, PACK_2), removed);
    }

    @Test
    void cliRequiresPackId() {
        assertThrows(ArgumentParserException.class, this::cli);
    }

    @Test
    void jsonRpcAcceptsSinglePackAndList() throws Exception {
        jsonRpc(Map.of("packId", PACK_1));
        jsonRpc(Map.of("packId", List.of(PACK_2)));
        jsonRpc(Map.of("packIds", List.of(PACK_1, PACK_2)));
        assertEquals(List.of(PACK_1, PACK_2, PACK_1, PACK_2), removed);
    }

    @Test
    void unknownPackIsReportedAsUserError() {
        final var error = assertThrows(UserErrorException.class, () -> jsonRpc(Map.of("packId", UNKNOWN_PACK)));
        assertEquals("Failed to uninstall sticker pack " + UNKNOWN_PACK + ": Sticker pack not found",
                error.getMessage());
    }

    private void cli(final String... options) throws Exception {
        final var parser = ArgumentParsers.newFor("signal-cli", DefaultSettings.VERSION_0_9_0_DEFAULT_SETTINGS)
                .includeArgumentNamesAsKeysInResult(true)
                .build();
        command.attachToSubparser(parser.addSubparsers().addParser(command.getName()));
        final var args = new ArrayList<>(List.of(command.getName()));
        args.addAll(List.of(options));
        command.handleCommand(parser.parseArgs(args.toArray(String[]::new)), manager(), writer);
    }

    private void jsonRpc(final Map<String, Object> request) throws Exception {
        command.handleCommand(request, manager(), writer);
    }

    private Manager manager() {
        final var delegate = ManagerMock.create(null);
        return (Manager) Proxy.newProxyInstance(Manager.class.getClassLoader(),
                new Class<?>[]{Manager.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("uninstallStickerPack")) {
                        final var packId = Hex.toStringCondensed(((StickerPackId) args[0]).serialize());
                        if (packId.equals(UNKNOWN_PACK)) {
                            throw new InvalidStickerException("Sticker pack not found");
                        }
                        removed.add(packId);
                        return null;
                    }
                    return method.invoke(delegate, args);
                });
    }
}
