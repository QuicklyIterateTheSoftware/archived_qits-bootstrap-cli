package eu.wohlben.qits.cli.bootstrap.platform;

import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/** One question to one name server, against a server of the test's own. */
class ZoneServersTest {

    @Test
    void theAddressIsReadAndAMissingNameIsEmpty() throws Exception {
        try (DatagramSocket socket = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            Thread server = Thread.ofVirtual().start(() -> serve(socket));
            var address = new InetSocketAddress(InetAddress.getLoopbackAddress(),
                    socket.getLocalPort());

            assertThat(ZoneServers.addresses(address, "idp.qits.example.test"))
                    .containsExactly("10.231.8.206");
            assertThat(ZoneServers.addresses(address, "none.qits.example.test")).isEmpty();
            socket.close();
            server.join();
        }
    }

    /** Answers a name that begins with {@code idp} with one address, and any other with NXDOMAIN. */
    private static void serve(DatagramSocket socket) {
        try {
            while (true) {
                DatagramPacket packet = new DatagramPacket(new byte[512], 512);
                socket.receive(packet);
                byte[] asked = Arrays.copyOf(packet.getData(), packet.getLength());
                boolean known = asked[13] == 'i';
                int end = 12;
                while (asked[end] != 0) {
                    end += asked[end] + 1;
                }
                ByteBuffer answer = ByteBuffer.allocate(512).put(asked, 0, end + 5);
                answer.putShort(2, (short) (known ? 0x8400 : 0x8403));
                answer.putShort(6, (short) (known ? 1 : 0)).putShort(8, (short) 0)
                        .putShort(10, (short) 0);
                if (known) {
                    answer.putShort((short) 0xC00C).putShort((short) 1).putShort((short) 1)
                            .putInt(60).putShort((short) 4)
                            .put(new byte[] {10, (byte) 231, 8, (byte) 206});
                }
                socket.send(new DatagramPacket(answer.array(), answer.position(),
                        packet.getSocketAddress()));
            }
        } catch (java.io.IOException closed) {
            // The test is over.
        }
    }
}
