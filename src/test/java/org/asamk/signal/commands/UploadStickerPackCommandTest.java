package org.asamk.signal.commands;

import net.sourceforge.argparse4j.ArgumentParsers;
import net.sourceforge.argparse4j.DefaultSettings;

import org.asamk.signal.manager.Manager;
import org.asamk.signal.manager.api.StickerPackId;
import org.asamk.signal.manager.api.StickerPackUrl;
import org.asamk.signal.output.JsonWriter;
import org.asamk.signal.testutil.ManagerMock;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class UploadStickerPackCommandTest {

    private static final String PATH = "manifest.json";

    private final UploadStickerPackCommand command = new UploadStickerPackCommand();
    private final JsonWriter writer = ignored -> {};
    private final List<Boolean> installs = new ArrayList<>();

    @Test
    void cliInstallsPackUnlessDisabled() throws Exception {
        cli(PATH);
        cli("--no-install", PATH);
        assertEquals(List.of(true, false), installs);
    }

    @Test
    void jsonRpcInstallsPackUnlessDisabled() throws Exception {
        jsonRpc(Map.of("path", PATH));
        jsonRpc(Map.of("path", PATH, "noInstall", false));
        jsonRpc(Map.of("path", PATH, "noInstall", true));
        assertEquals(List.of(true, true, false), installs);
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
                    if (method.getName().equals("uploadStickerPack")) {
                        assertEquals(new File(PATH), args[0]);
                        installs.add((Boolean) args[1]);
                        return new StickerPackUrl(StickerPackId.deserialize(new byte[16]), new byte[32]);
                    }
                    return method.invoke(delegate, args);
                });
    }
}
