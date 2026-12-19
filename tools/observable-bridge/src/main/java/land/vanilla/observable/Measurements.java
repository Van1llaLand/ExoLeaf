package land.vanilla.observable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.World;
import ru.moonlightproject.dev.exoleaf.profiler.TickKind;
import ru.moonlightproject.dev.exoleaf.profiler.TickProfiler;

final class Measurements implements TickProfiler {
    private final Map<Thread, Collector> threads = new ConcurrentHashMap<>();
    private final int maxResultEntries;
    private final int maxTrackedEntries;
    private final AtomicInteger trackedRows = new AtomicInteger();
    private final AtomicBoolean trackingTruncated = new AtomicBoolean();

    Measurements(int maxResultEntries, int maxTrackedEntries) {
        this.maxResultEntries = maxResultEntries;
        this.maxTrackedEntries = maxTrackedEntries;
    }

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
            if (this.maxTrackedEntries > 0 && !this.reserveTrackedRow()) {
                this.trackingTruncated.set(true);
                return;
            }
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
    Snapshot snapshot() {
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
        Comparator<ObservableWire.Row> byTotalTime = Comparator.comparingLong(ObservableWire.Row::nanos);
        PriorityQueue<ObservableWire.Row> top = this.maxResultEntries == 0
            ? null
            : new PriorityQueue<>(Math.max(1, Math.min(1024, this.maxResultEntries)), byTotalTime);
        List<ObservableWire.Row> result = new ArrayList<>(
            top == null ? combined.size() : Math.min(combined.size(), this.maxResultEntries)
        );
        for (Timing timing : combined.values()) {
            ObservableWire.Row row = new ObservableWire.Row(timing.world, timing.x, timing.y, timing.z,
                timing.entityId, timing.type, timing.nanos, timing.calls);
            if (top == null) {
                result.add(row);
            } else if (top.size() < this.maxResultEntries) {
                top.add(row);
            } else if (byTotalTime.compare(row, top.peek()) > 0) {
                top.poll();
                top.add(row);
            }
        }
        if (top != null) result.addAll(top);
        result.sort(byTotalTime.reversed());
        return new Snapshot(result, this.trackingTruncated.get(),
            this.maxResultEntries > 0 && combined.size() > this.maxResultEntries);
    }

    private boolean reserveTrackedRow() {
        while (true) {
            int current = this.trackedRows.get();
            if (current >= this.maxTrackedEntries) return false;
            if (this.trackedRows.compareAndSet(current, current + 1)) return true;
        }
    }

    record Snapshot(List<ObservableWire.Row> rows, boolean trackingTruncated, boolean resultTruncated) {}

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
