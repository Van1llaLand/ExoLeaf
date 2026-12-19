package land.vanilla.observable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

final class ObservableWire {
    static final String IN = "observable:channel-c2s";
    static final String OUT = "observable:channel-s2c";
    private static final String C2S = "observable.net.C2SPacket$";
    private static final String S2C = "observable.net.S2CPacket$";
    private static final int PART_BYTES = 30_000;

    record Request(boolean availability, int seconds, boolean sample) {}
    record Row(String world, int x, int y, int z, int entityId, String type, long nanos, int calls) {}

    static Request request(byte[] packet) throws IOException {
        if (packet.length > 512) throw new IOException("Oversized Observable request");
        Reader envelope = unwrapByteArray(packet);
        int nameLength = envelope.length(100);
        String name = new String(envelope.bytes(nameLength), StandardCharsets.UTF_8);
        if (!name.equals(C2S + "RequestAvailability") && !name.equals(C2S + "InitTPSProfile")) {
            String safeName = name.replaceAll("[^A-Za-z0-9_.$]", "?");
            throw new IOException("Unknown Observable request type (remaining=" + envelope.remaining()
                + ", packetHex=" + HexFormat.of().formatHex(packet) + "): " + safeName);
        }
        byte[] compressed = envelope.bytes(envelope.length(512));
        if (envelope.remaining() != 0) throw new IOException("Trailing request bytes");
        byte[] payload;
        try (GZIPInputStream input = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            payload = input.readNBytes(65);
        }
        if (payload.length > 64) throw new IOException("Oversized inflated request");
        if (name.equals(C2S + "RequestAvailability")) {
            if (payload.length != 0) throw new IOException("Unexpected availability body");
            return new Request(true, 0, false);
        }
        Reader reader = new Reader(payload);
        int seconds = 0;
        boolean sample = false;
        while (reader.remaining() > 0) {
            switch ((int) reader.varint()) {
                case 8 -> {
                    long duration = reader.varint();
                    if (duration < 1 || duration > 60) throw new IOException("Invalid profiling duration");
                    seconds = (int) duration;
                }
                case 16 -> sample = reader.varint() != 0;
                default -> throw new IOException("Unknown profiling field");
            }
        }
        if (seconds == 0) throw new IOException("Missing duration");
        return new Request(false, seconds, sample);
    }

    private static Reader unwrapByteArray(byte[] packet) throws IOException {
        Reader outer = new Reader(packet);
        long length = outer.varint();
        if (length >= 0 && length == outer.remaining()) {
            return new Reader(outer.bytes((int) length));
        }
        return new Reader(packet);
    }

    static List<byte[]> availability(boolean allowed) throws IOException {
        Writer body = new Writer();
        // A top-level kotlinx.serialization ProtoBuf enum is its bare ordinal.
        body.varint(allowed ? 0 : 1);
        return frame("Availability", body);
    }

    static List<byte[]> started(long endMillis) throws IOException {
        Writer body = new Writer();
        body.number(1, endMillis);
        return frame("ProfilingStarted", body);
    }

    static List<byte[]> signal(String type) throws IOException {
        return frame(type, new Writer());
    }

    static List<byte[]> result(List<Row> rows, int ticks) throws IOException {
        Writer result = new Writer();
        Writer data = new Writer();
        writeGroups(data, 1, rows, true);
        writeGroups(data, 2, rows, false);
        // Required nullable properties are represented by absent fields.
        data.number(4, ticks);
        result.message(1, data);
        return frame("ProfilingResult", result);
    }

    private static void writeGroups(Writer data, int field, List<Row> rows, boolean entities) {
        Map<String, Writer> worlds = new LinkedHashMap<>();
        for (Row row : rows) {
            if ((row.entityId() >= 0) != entities) continue;
            Writer value = worlds.computeIfAbsent(row.world(), world -> {
                Writer mapEntry = new Writer();
                mapEntry.string(1, world);
                return mapEntry;
            });
            Writer entry = new Writer();
            if (entities) entry.number(1, row.entityId());
            Writer position = new Writer();
            position.number(1, row.x());
            position.number(2, row.y());
            position.number(3, row.z());
            entry.message(2, position);
            entry.string(3, row.type());
            entry.fixedDouble(4, row.nanos() / (double) row.calls());
            entry.number(5, row.calls());
            Writer traces = new Writer();
            traces.string(1, "");
            traces.string(2, "");
            traces.number(4, 0);
            entry.message(6, traces);
            value.message(2, entry);
        }
        for (Writer world : worlds.values()) {
            data.message(field, world);
        }
    }

    private static List<byte[]> frame(String type, Writer message) throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            message.bytes.writeTo(gzip);
        }
        Writer envelope = new Writer();
        envelope.fieldBytes((S2C + type).getBytes(StandardCharsets.UTF_8));
        envelope.fieldBytes(compressed.toByteArray());
        byte[] payload = envelope.bytes.toByteArray();
        List<byte[]> packets = new ArrayList<>();
        int count = (payload.length + PART_BYTES - 1) / PART_BYTES;
        for (int part = 0; part < count; part++) {
            ByteArrayOutputStream packet = new ByteArrayOutputStream();
            if (count == 1) packet.write(3);
            else if (part == 0) {
                packet.write(0);
                for (int shift = 24; shift >= 0; shift -= 8) packet.write(count >>> shift);
            } else packet.write(part == count - 1 ? 2 : 1);
            int start = part * PART_BYTES;
            packet.write(payload, start, Math.min(PART_BYTES, payload.length - start));
            Writer transport = new Writer();
            // Bukkit's sendPluginMessage bypasses Architectury's BYTE_ARRAY codec.
            transport.fieldBytes(packet.toByteArray());
            packets.add(transport.bytes.toByteArray());
        }
        return packets;
    }

    private static final class Writer {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        void varint(long value) {
            while ((value & ~127L) != 0) {
                this.bytes.write((int) value & 127 | 128);
                value >>>= 7;
            }
            this.bytes.write((int) value);
        }

        void number(int field, long value) {
            this.varint(field << 3);
            this.varint(value);
        }

        void fieldBytes(byte[] value) {
            this.varint(value.length);
            this.bytes.writeBytes(value);
        }

        void string(int field, String value) {
            this.varint(field << 3 | 2);
            this.fieldBytes(value.getBytes(StandardCharsets.UTF_8));
        }

        void message(int field, Writer value) {
            this.varint(field << 3 | 2);
            this.fieldBytes(value.bytes.toByteArray());
        }

        void fixedDouble(int field, double value) {
            this.varint(field << 3 | 1);
            long bits = Double.doubleToRawLongBits(value);
            for (int shift = 0; shift < 64; shift += 8) this.bytes.write((int) (bits >>> shift));
        }
    }

    private static final class Reader {
        final byte[] data;
        int offset;

        Reader(byte[] data) {
            this.data = data;
        }

        int remaining() {
            return this.data.length - this.offset;
        }

        long varint() throws IOException {
            long result = 0;
            for (int shift = 0; shift < 64 && this.remaining() > 0; shift += 7) {
                int next = this.data[this.offset++] & 255;
                if (shift == 63 && next > 1) break;
                result |= (long) (next & 127) << shift;
                if (next < 128) return result;
            }
            throw new IOException("Invalid varint");
        }

        int length(int max) throws IOException {
            long length = this.varint();
            if (length < 0 || length > max || length > this.remaining()) throw new IOException("Invalid payload length");
            return (int) length;
        }

        byte[] bytes(int size) {
            byte[] result = java.util.Arrays.copyOfRange(this.data, this.offset, this.offset + size);
            this.offset += size;
            return result;
        }
    }
}
