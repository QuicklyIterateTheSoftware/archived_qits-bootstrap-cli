package eu.wohlben.qits.cli.bootstrap.platform;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * <b>What the zone's own name servers answer</b> (qits-4838). A resolver keeps "no such name" for
 * up to an hour, so a wait for a new record asks the servers that hold the zone, which keep
 * nothing.
 * <p>
 * One question over UDP, written out. The JDK's DNS provider is JNDI, which finds its classes by
 * name: the native binary may lack them, and only a real run would show it.
 */
public class ZoneServers {

    private static final int PORT = 53;
    private static final int TYPE_A = 1;
    private static final int TYPE_NS = 2;
    private static final int NO_SUCH_NAME = 3;
    private static final int TRIES = 3;
    private static final int TIMEOUT_MILLIS = 2000;

    /** The IPv4 addresses each name server of {@code zone} answers for {@code name}, by server. */
    public Map<String, List<String>> addresses(String zone, String name) throws IOException {
        Map<String, List<String>> answers = new TreeMap<>();
        for (String server : ask(new InetSocketAddress(ownResolver(), PORT), zone, TYPE_NS)) {
            answers.put(server, addresses(
                    new InetSocketAddress(InetAddress.getByName(server), PORT), name));
        }
        return answers;
    }

    /** The IPv4 addresses one server answers, none when it says there is no such name. */
    static List<String> addresses(InetSocketAddress server, String name) throws IOException {
        return ask(server, name, TYPE_A);
    }

    /** This container's own resolver, which finds the zone's servers. */
    private static InetAddress ownResolver() throws IOException {
        for (String line : PrivateEdgeResolvers.ownResolvConf().lines().toList()) {
            String[] fields = line.strip().split("\\s+");
            if (fields.length >= 2 && fields[0].equals("nameserver")) {
                return InetAddress.getByName(fields[1]);
            }
        }
        throw new IOException("no nameserver in this container's resolv.conf");
    }

    private static List<String> ask(InetSocketAddress server, String name, int type)
            throws IOException {
        int id = ThreadLocalRandom.current().nextInt(1 << 16);
        byte[] question = question(id, name, type);
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.connect(server);
            socket.setSoTimeout(TIMEOUT_MILLIS);
            for (int tries = 0; tries < TRIES; tries++) {
                socket.send(new DatagramPacket(question, question.length));
                DatagramPacket packet = new DatagramPacket(new byte[4096], 4096);
                try {
                    do {
                        socket.receive(packet);
                    } while (packet.getLength() < 12
                            || ByteBuffer.wrap(packet.getData()).getShort(0) != (short) id);
                } catch (SocketTimeoutException silent) {
                    continue;
                }
                try {
                    return records(ByteBuffer.wrap(
                            Arrays.copyOf(packet.getData(), packet.getLength())), type);
                } catch (BufferUnderflowException | IndexOutOfBoundsException broken) {
                    throw new IOException(server + " answered " + name + " unreadably", broken);
                }
            }
        }
        throw new IOException(server + " did not answer for " + name);
    }

    private static byte[] question(int id, String name, int type) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeShort(id);
        out.writeShort(0x0100); // Recursion, for the own resolver; a zone's server ignores it.
        out.writeShort(1);
        out.write(new byte[6]);
        for (String label : name.replaceAll("\\.$", "").split("\\.")) {
            byte[] text = label.getBytes(StandardCharsets.US_ASCII);
            out.writeByte(text.length);
            out.write(text);
        }
        out.writeByte(0);
        out.writeShort(type);
        out.writeShort(1);
        return bytes.toByteArray();
    }

    private static List<String> records(ByteBuffer answer, int type) throws IOException {
        int code = answer.getShort(2) & 0xF;
        if (code == NO_SUCH_NAME) {
            return List.of();
        }
        if (code != 0 || (answer.getShort(2) & 0x0200) != 0) {
            throw new IOException("the name server answered " + (code != 0 ? "error " + code
                    : "with more than one packet holds"));
        }
        int questions = answer.getShort(4);
        int count = answer.getShort(6);
        answer.position(12);
        for (int i = 0; i < questions; i++) {
            name(answer);
            answer.getInt();
        }
        List<String> values = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            name(answer);
            int found = answer.getShort();
            answer.position(answer.position() + 6); // class and TTL
            int end = (answer.getShort() & 0xFFFF) + answer.position();
            if (found == type && type == TYPE_NS) {
                values.add(name(answer));
            } else if (found == type) {
                byte[] address = new byte[4];
                answer.get(address);
                values.add(InetAddress.getByAddress(address).getHostAddress());
            }
            answer.position(end);
        }
        return List.copyOf(values);
    }

    /** Reads a name and leaves {@code at} behind it. A pointer only ever leads backwards. */
    private static String name(ByteBuffer at) {
        List<String> labels = new ArrayList<>();
        ByteBuffer read = at;
        int length;
        while ((length = read.get() & 0xFF) != 0) {
            if (length >= 0xC0) {
                int here = read.position() - 1;
                int target = (length & 0x3F) << 8 | read.get() & 0xFF;
                if (target >= here) {
                    throw new IndexOutOfBoundsException("a name points forward");
                }
                read = read.duplicate().position(target);
                continue;
            }
            byte[] label = new byte[length];
            read.get(label);
            labels.add(new String(label, StandardCharsets.US_ASCII));
        }
        return String.join(".", labels);
    }
}
