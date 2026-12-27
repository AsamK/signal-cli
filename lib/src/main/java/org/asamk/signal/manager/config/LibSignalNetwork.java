package org.asamk.signal.manager.config;

import org.asamk.signal.manager.util.Utils;
import org.signal.libsignal.net.Network;
import org.signal.network.config.SignalProxy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.Map;
import java.util.Optional;

/**
 * Creates the libsignal network on first use and shares it between all accounts.
 * <p>
 * Every {@link Network} has its own native threads, which are only released by a finalizer. GraalVM native images
 * never run finalizers, so there a network can't be released once it has been created.
 */
public class LibSignalNetwork {

    private static final Logger logger = LoggerFactory.getLogger(LibSignalNetwork.class);

    private final Network.Environment environment;
    private final String userAgent;
    private final Optional<SignalProxy> tlsProxy;

    private Network network;

    LibSignalNetwork(
            final Network.Environment environment,
            final String userAgent,
            final Optional<SignalProxy> tlsProxy
    ) {
        this.environment = environment;
        this.userAgent = userAgent;
        this.tlsProxy = tlsProxy;
    }

    public synchronized Network get() {
        if (network == null) {
            network = new Network(environment, userAgent, Map.of(), Network.BuildVariant.PRODUCTION);
            setProxy(network);
        }
        return network;
    }

    private void setProxy(final Network network) {
        if (tlsProxy.isPresent()) {
            try {
                network.setProxy(tlsProxy.get().getHost(), tlsProxy.get().getPort());
            } catch (IOException e) {
                logger.warn("Failed to set Signal TLS proxy", e);
            }
            return;
        }
        final var proxy = Utils.getHttpsProxy();
        if (proxy.address() instanceof InetSocketAddress addr) {
            switch (proxy.type()) {
                case Proxy.Type.DIRECT -> {
                }
                case Proxy.Type.HTTP -> {
                    try {
                        network.setProxy("http", addr.getHostName(), addr.getPort(), null, null);
                    } catch (IOException e) {
                        logger.warn("Failed to set http proxy", e);
                    }
                }
                case Proxy.Type.SOCKS -> {
                    try {
                        network.setProxy("socks", addr.getHostName(), addr.getPort(), null, null);
                    } catch (IOException e) {
                        logger.warn("Failed to set socks proxy", e);
                    }
                }
            }
        }
    }
}
