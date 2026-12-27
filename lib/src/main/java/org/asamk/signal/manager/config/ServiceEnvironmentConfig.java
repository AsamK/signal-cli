package org.asamk.signal.manager.config;

import org.asamk.signal.manager.api.ServiceEnvironment;
import org.signal.libsignal.protocol.ecc.ECPublicKey;
import org.signal.network.config.SignalServiceConfiguration;

import java.util.List;

public record ServiceEnvironmentConfig(
        ServiceEnvironment type,
        LibSignalNetwork libSignalNetwork,
        SignalServiceConfiguration signalServiceConfiguration,
        List<ECPublicKey> unidentifiedSenderTrustRoots,
        String cdsiMrenclave,
        List<String> svr2Mrenclaves
) {}
