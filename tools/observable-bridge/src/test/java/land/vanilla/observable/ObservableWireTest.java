package land.vanilla.observable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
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

        ObservableClientEmulator.Payload reply =
            ObservableClientEmulator.decodeSingleServerPacket(ObservableWire.availability(true).getFirst());
        check(reply.type().equals("observable.net.S2CPacket$Availability"),
            "availability response type differs from Observable");
        check(Arrays.equals(reply.data(), new byte[] { 0 }),
            "availability enum ordinal differs from Observable");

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

        private static Payload decodeSingleServerPacket(byte[] packet) throws IOException {
            if (packet.length < 2 || packet[0] != 3) {
                throw new IOException("Expected Architectury ONLY frame");
            }

            Reader reader = new Reader(Arrays.copyOfRange(packet, 1, packet.length));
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

            private byte[] readByteArray() throws IOException {
                int length = this.readLength();
                if (length < 0 || length > this.remaining()) throw new IOException("Invalid byte-array length");
                byte[] result = Arrays.copyOfRange(this.data, this.offset, this.offset + length);
                this.offset += length;
                return result;
            }

            private String readUtf() throws IOException {
                return new String(this.readByteArray(), StandardCharsets.UTF_8);
            }
        }
    }
}
