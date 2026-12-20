import java.io.IOException;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http3.server.HTTP3ServerConnectionFactory;
import org.eclipse.jetty.quic.quiche.server.QuicheServerConnector;
import org.eclipse.jetty.quic.quiche.server.QuicheServerQuicConfiguration;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ssl.SslContextFactory;

/**
 * JettyBenchServer's HTTP/3 counterpart, over Cloudflare's quiche. Arguments:
 * port, PKCS#12 keystore, its password.
 */
public class JettyH3BenchServer {

    private static final byte[] HELLO = "Hello, World!".getBytes(StandardCharsets.UTF_8);

    public static void main(String[] args) throws Exception {
        Server server = new Server();

        HttpConfiguration configuration = new HttpConfiguration();
        configuration.setSendServerVersion(false);
        configuration.addCustomizer(new SecureRequestCustomizer());

        SslContextFactory.Server tls = new SslContextFactory.Server();
        tls.setKeyStorePath(Path.of(args[1]).toAbsolutePath().toString());
        tls.setKeyStorePassword(args[2]);

        // quiche reads the certificate and key from PEM files, which Jetty writes here
        Path work = Files.createTempDirectory("jetty-quiche");
        work.toFile().deleteOnExit();
        QuicheServerQuicConfiguration quic = new QuicheServerQuicConfiguration(work);
        // room for the client's control and QPACK streams and for its requests,
        // the same limits as NettyH3BenchServer: without them this Jetty
        // allows nothing on the client's unidirectional streams
        quic.setUnidirectionalMaxStreams(16);
        quic.setUnidirectionalStreamMaxData(1000000);
        quic.setBidirectionalMaxStreams(100);
        quic.setRemoteBidirectionalStreamMaxData(1000000);
        quic.setSessionMaxData(10000000);
        // Room for a burst from every connection at once. With the system's
        // default this Jetty loses packets, after which some connections stop
        // answering altogether and their requests never finish
        QuicheServerConnector connector = new QuicheServerConnector(server, tls, quic,
                new HTTP3ServerConnectionFactory(configuration)) {
            @Override
            protected DatagramChannel openDatagramChannel() throws IOException {
                DatagramChannel channel = super.openDatagramChannel();
                channel.setOption(StandardSocketOptions.SO_RCVBUF, 4 * 1024 * 1024);
                return channel;
            }
        };
        connector.setPort(Integer.parseInt(args[0]));
        server.addConnector(connector);

        server.setHandler(new Handler.Abstract.NonBlocking() {
            @Override
            public boolean handle(Request request, Response response, Callback callback) {
                response.setStatus(200);
                response.getHeaders().put(HttpHeader.CONTENT_TYPE, "text/plain");
                response.write(true, ByteBuffer.wrap(HELLO), callback);
                return true;
            }
        });
        server.start();
        server.join();
    }
}
