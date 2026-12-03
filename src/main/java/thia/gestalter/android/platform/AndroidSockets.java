package thia.gestalter.android.platform;

import java.io.IOException;
import java.net.*;
import javax.net.ssl.*;
import thia.gestalter.core.RelaySocket;

/** Sockets for the Olymp relay: TLS with SNI and hostname verification, plain only for loopback origins. */
public final class AndroidSockets implements RelaySocket.Connector {
    @Override public Socket open(String host, int port, boolean secure) throws IOException {
        Socket raw = new Socket();
        try {
            raw.connect(new InetSocketAddress(host, port), 5000);
            if (!secure) return raw;
            SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                    .createSocket(raw, host, port, true);
            SSLParameters parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(parameters);
            tls.startHandshake();
            return tls;
        } catch (IOException error) {
            raw.close();
            throw error;
        }
    }
}
