package land.vanilla.observable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public final class ObservableWireTest {
    // Observable 5.4.4 RequestAvailability, wrapped as observed at the Bukkit listener.
    private static final String CLIENT_AVAILABILITY_HEX =
        "422c6f627365727661626c652e6e65742e4332535061636b65742452657175657374417661696c6162696c697479"
            + "141f8b08000000000000ff03000000000000000000";

    public static void main(String[] args) throws Exception {
        byte[] clientAvailability = ObservableClientEmulator.encodeRequest(
            "observable.net.C2SPacket$RequestAvailability", new byte[0]);
        check(clientAvailability.length == 66, "Observable codec envelope must be 66 bytes");
        byte[] pluginMessage = ObservableClientEmulator.withLengthPrefix(clientAvailability);
        check(pluginMessage.length == 67, "availability packet must be 67 bytes at the plugin listener");
        check(Arrays.equals(pluginMessage, HexFormat.of().parseHex(CLIENT_AVAILABILITY_HEX)),
            "client availability packet hex differs");

        ObservableWire.Request request = ObservableWire.request(pluginMessage);
        check(request.availability() && request.seconds() == 0 && !request.sample(),
            "availability request was not decoded");
        check(ObservableWire.request(clientAvailability).availability(),
            "unwrapped client codec payload was not decoded");

        byte[] profileBody = new byte[] { 8, 30, 16, 1 };
        byte[] clientProfile = ObservableClientEmulator.withLengthPrefix(
            ObservableClientEmulator.encodeRequest("observable.net.C2SPacket$InitTPSProfile", profileBody));
        ObservableWire.Request profile = ObservableWire.request(clientProfile);
        check(!profile.availability() && profile.seconds() == 30 && profile.sample(),
            "profile request was not decoded");

        List<byte[]> availabilityReply = ObservableWire.availability(true);
        ObservableClientEmulator.Payload reply = ObservableClientEmulator.decodeServerPackets(availabilityReply);
        check(reply.type().equals("observable.net.S2CPacket$Availability"),
            "availability response type differs from Observable");
        check(Arrays.equals(reply.data(), new byte[] { 0 }),
            "availability enum ordinal differs from Observable");

        List<ObservableWire.Row> rows = new ArrayList<>();
        Random random = new Random(0x4f42534552564142L);
        for (int i = 0; i < 1_000; i++) {
            byte[] worldId = new byte[16];
            byte[] typeId = new byte[16];
            random.nextBytes(worldId);
            random.nextBytes(typeId);
            rows.add(new ObservableWire.Row(
                "world_" + HexFormat.of().formatHex(worldId),
                i, i % 256, -i, i,
                "entity_" + HexFormat.of().formatHex(typeId),
                1_000L + i, 1
            ));
        }
        List<byte[]> resultPackets = ObservableWire.result(rows, 20);
        check(resultPackets.size() > 1, "large profile result must use Architectury split framing");
        ObservableClientEmulator.Payload result =
            ObservableClientEmulator.decodeServerPackets(resultPackets);
        check(result.type().equals("observable.net.S2CPacket$ProfilingResult"),
            "profile result type differs from Observable");
        check(result.data().length > 30_000 && (result.data()[0] & 255) == 10,
            "profile result protobuf was not reconstructed");

        System.out.println("Observable wire compatibility tests passed.");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class ObservableClientEmulator {
        private record Payload(String type, byte[] data) {}

        private static byte[] encodeRequest(String type, byte[] protobuf) throws IOException {
            ByteArrayOutputStream compressed = new ByteArrayOutputStream();
            try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
                gzip.write(protobuf);
            }

            ByteArrayOutputStream packet = new ByteArrayOutputStream();
            writeUtf(packet, type);
            writeByteArray(packet, compressed.toByteArray());
            return packet.toByteArray();
        }

        private static byte[] withLengthPrefix(byte[] packet) {
            ByteArrayOutputStream framed = new ByteArrayOutputStream();
            writeByteArray(framed, packet);
            return framed.toByteArray();
        }

        private static Payload decodeServerPackets(List<byte[]> packets) throws IOException {
            ByteArrayOutputStream envelopeBytes = new ByteArrayOutputStream();
            int expectedParts = -1;
            for (int i = 0; i < packets.size(); i++) {
                Reader transport = new Reader(packets.get(i));
                byte[] architecturyPacket = transport.readByteArray();
                if (transport.remaining() != 0) throw new IOException("Trailing transport bytes");

                Reader frame = new Reader(architecturyPacket);
                int marker = frame.readUnsignedByte();
                if (packets.size() == 1 && marker == 3) {
                    envelopeBytes.writeBytes(frame.readBytes(frame.remaining()));
                } else if (i == 0 && marker == 0) {
                    expectedParts = frame.readInt();
                    if (expectedParts != packets.size() || expectedParts < 2) {
                        throw new IOException("Invalid Architectury split count");
                    }
                    envelopeBytes.writeBytes(frame.readBytes(frame.remaining()));
                } else {
                    int expectedMarker = i == packets.size() - 1 ? 2 : 1;
                    if (expectedParts != packets.size() || marker != expectedMarker) {
                        throw new IOException("Invalid Architectury split sequence");
                    }
                    envelopeBytes.writeBytes(frame.readBytes(frame.remaining()));
                }
            }

            Reader reader = new Reader(envelopeBytes.toByteArray());
            String type = reader.readUtf();
            byte[] compressed = reader.readByteArray();
            if (reader.remaining() != 0) throw new IOException("Trailing server payload bytes");
            try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
                return new Payload(type, gzip.readAllBytes());
            }
        }

        private static void writeUtf(ByteArrayOutputStream output, String value) {
            writeByteArray(output, value.getBytes(StandardCharsets.UTF_8));
        }

        private static void writeByteArray(ByteArrayOutputStream output, byte[] value) {
            writeVarint(output, value.length);
            output.writeBytes(value);
        }

        private static void writeVarint(ByteArrayOutputStream output, int value) {
            while ((value & ~127) != 0) {
                output.write(value & 127 | 128);
                value >>>= 7;
            }
            output.write(value);
        }

        private static final class Reader {
            private final byte[] data;
            private int offset;

            private Reader(byte[] data) {
                this.data = data;
            }

            private int remaining() {
                return this.data.length - this.offset;
            }

            private int readUnsignedByte() throws IOException {
                if (this.remaining() == 0) throw new IOException("Truncated packet");
                return this.data[this.offset++] & 255;
            }

            private int readLength() throws IOException {
                int value = 0;
                for (int shift = 0; shift < 35; shift += 7) {
                    if (this.remaining() == 0) throw new IOException("Truncated VarInt");
                    int next = this.data[this.offset++] & 255;
                    value |= (next & 127) << shift;
                    if ((next & 128) == 0) return value;
                }
                throw new IOException("Invalid VarInt");
            }

            private int readInt() throws IOException {
                if (this.remaining() < 4) throw new IOException("Truncated packet");
                int value = 0;
                for (int i = 0; i < 4; i++) value = (value << 8) | (this.data[this.offset++] & 255);
                return value;
            }

            private byte[] readBytes(int length) throws IOException {
                if (length < 0 || length > this.remaining()) throw new IOException("Invalid payload length");
                byte[] result = Arrays.copyOfRange(this.data, this.offset, this.offset + length);
                this.offset += length;
                return result;
            }

            private byte[] readByteArray() throws IOException {
                int length = this.readLength();
                return this.readBytes(length);
            }

            private String readUtf() throws IOException {
                return new String(this.readByteArray(), StandardCharsets.UTF_8);
            }
        }
    }
}
