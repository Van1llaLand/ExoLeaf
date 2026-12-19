package land.vanilla.observable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.World;
import ru.moonlightproject.dev.exoleaf.profiler.TickKind;
import ru.moonlightproject.dev.exoleaf.profiler.TickProfiler;

final class Measurements implements TickProfiler {
    private static final int MAX_ROWS = 16_384;
    private final Map<Thread, Collector> threads = new ConcurrentHashMap<>();
    private final AtomicInteger rows = new AtomicInteger();

    @Override
    public void onTickEnd(TickKind kind, World world, int x, int y, int z, String type, int entityId,
                          UUID entityUuid, long nanos) {
        // Chunk timing is inclusive and Observable has no separate chunk category.
        if (kind == TickKind.CHUNK) return;
        Thread thread = Thread.currentThread();
        Collector collector = this.threads.get(thread);
        if (collector == null) {
            collector = this.threads.computeIfAbsent(thread, ignored -> new Collector());
        }
        Key probe = collector.probe;
        probe.reset(world, x, y, z, entityUuid);
        Timing timing = collector.timings.get(probe);
        if (timing == null) {
            if (this.rows.get() >= MAX_ROWS || this.rows.incrementAndGet() > MAX_ROWS) return;
            Key stored = new Key();
            stored.reset(world, x, y, z, entityUuid);
            timing = new Timing(world.getKey().toString());
            collector.timings.put(stored, timing);
        }
        timing.x = x;
        timing.y = y;
        timing.z = z;
        timing.entityId = entityId;
        timing.type = type;
        timing.nanos += nanos;
        timing.calls++;
    }

    /** Called only after the tick threads have finished and the registration has closed. */
    List<ObservableWire.Row> snapshot() {
        Map<Key, Timing> combined = new HashMap<>();
        for (Collector collector : this.threads.values()) {
            for (var entry : collector.timings.entrySet()) {
                combined.merge(entry.getKey(), entry.getValue(), (first, second) -> {
                    second.nanos += first.nanos;
                    second.calls += first.calls;
                    return second;
                });
            }
        }
        List<ObservableWire.Row> result = new ArrayList<>(combined.size());
        for (Timing timing : combined.values()) {
            result.add(new ObservableWire.Row(timing.world, timing.x, timing.y, timing.z,
                timing.entityId, timing.type, timing.nanos, timing.calls));
        }
        return result;
    }

    private static final class Collector {
        final Key probe = new Key();
        final Map<Key, Timing> timings = new HashMap<>();
    }

    private static final class Key {
        World world;
        UUID entity;
        int x;
        int y;
        int z;
        int hash;

        void reset(World world, int x, int y, int z, UUID entity) {
            this.world = world;
            this.entity = entity;
            this.x = x;
            this.y = y;
            this.z = z;
            this.hash = 31 * System.identityHashCode(world) + (entity == null ? (31 * x + y) * 31 + z : entity.hashCode());
        }

        @Override public int hashCode() {
            return this.hash;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Key key) || this.world != key.world) return false;
            if (this.entity != null) return this.entity.equals(key.entity);
            return key.entity == null && this.x == key.x && this.y == key.y && this.z == key.z;
        }
    }

    private static final class Timing {
        final String world;
        String type;
        int x;
        int y;
        int z;
        int entityId;
        int calls;
        long nanos;

        Timing(String world) {
            this.world = world;
        }
    }
}
