package me.cortex.voxy.client.core.util;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import me.cortex.voxy.common.Logger;

import java.util.Arrays;
import java.util.Random;

//Tracks a ring and load/unload positions
// can process N of these load/unload positions
public class RingTracker {
    /** {@code VOXY_NEAR_FIRST=0} restores the order from before PR #66: pending loads, then unloads, in
     *  hash-map order, instead of loads nearest the centre first. RenderGenerationService reads the same
     *  variable for its build-queue priority. */
    private static final boolean NEAR_FIRST = !"0".equals(System.getenv("VOXY_NEAR_FIRST"));

    private final Long2ByteOpenHashMap operations = new Long2ByteOpenHashMap(1<<13);
    // Keep operations authoritative so moves and resizes can cancel pending
    // changes. Rebuild the order only when the requested circle changes.
    private long[] pending = new long[0];
    private final int[] distances;
    private int cursor;
    private int limit;
    private boolean dirty = true;
    private final int[] boundDist;
    private final int radius;
    private int centerX;
    private int centerZ;

    public RingTracker(int radius, int centerX, int centerZ, boolean fill) {
        this(null, radius, centerX, centerZ, fill);
    }

    public RingTracker(RingTracker stealFrom, int radius, int centerX, int centerZ, boolean fill) {
        this.centerX = centerX;
        this.centerZ = centerZ;
        this.radius = radius;
        this.distances = new int[radius * radius + 1];
        this.boundDist = generateBoundingHalfCircleDistance(radius);
        if (stealFrom != null) {
            this.operations.putAll(stealFrom.operations);
            stealFrom.operations.clear();
        }
        if (fill) {
            this.fillRing(true);
        }
    }

    private static long pack(int x, int z) {
        return Integer.toUnsignedLong(x)|(Integer.toUnsignedLong(z)<<32);
    }

    private void fillRing(boolean load) {
        this.dirty = true;
        for (int i = 0; i <= this.radius*2; i++) {
            int x = this.centerX + i - this.radius;
            int d = this.boundDist[i];
            for (int z = this.centerZ-d; z <= this.centerZ+d; z++) {
                int res = this.operations.addTo(pack(x, z), (byte) (load?1:-1));
                if ((load&&0<res)||(((!load)&&res<0))) {
                    throw new IllegalStateException();
                }
            }
        }
    }

    public void unload() {
        this.fillRing(false);
    }

    //Moves the center from old to new and updates the operations map
    public void moveCenter(int x, int z) {
        if (x == this.centerX && z == this.centerZ) return;
        this.dirty = true;
        //TODO, if the new center is greater than radius from current, unload all current and load all at new
        if (this.radius+1<Math.abs(x-this.centerX) || this.radius+1<Math.abs(z-this.centerZ)) {
            this.fillRing(false);
            this.centerX = x;
            this.centerZ = z;
            this.fillRing(true);
        } else {
            if (x != this.centerX) {
                moveX(x - this.centerX);
            }
            if (z != this.centerZ) {
                moveZ(z - this.centerZ);
            }
        }
    }

    private void moveZ(int delta) {
        if (delta == 0) return;
        //Since +- 1 is the most common operation, fastpath it
        if (delta == -1 || delta == 1) {
            for (int i = 0; i <= this.radius * 2; i++) {
                int x = this.centerX + i - this.radius;
                //Multiply by the delta since its +-1 it also then makes it the correct orientation
                int d = this.boundDist[i]*delta;
                int pz = this.centerZ+d+delta;//Point to add (we need to offset by 1 in the mov direction)
                int nz = this.centerZ-d;//Point to rem
                if (0<this.operations.addTo(pack(x, pz), (byte) 1))//Load point
                    throw new IllegalStateException("x: "+x+", z: "+pz+" state: "+this.operations.get(pack(x, pz)));
                if (this.operations.addTo(pack(x, nz), (byte) -1)<0)//Unload point
                    throw new IllegalStateException("x: "+x+", z: "+nz+" state: "+this.operations.get(pack(x, nz)));
            }
            this.centerZ += delta;
        } else {
            int sDelta = Integer.signum(delta);
            for (int i = 0; i <= this.radius * 2; i++) {
                int x = this.centerX + i - this.radius;
                //Multiply by the delta since its +-1 it also then makes it the correct orientation
                int d = this.boundDist[i]*sDelta;
                int pz = this.centerZ+d;//Point to add (we need to offset by 1 in the mov direction)
                for (int z = pz + (sDelta<0?delta:1); z <= pz + (sDelta<0?-1:delta); z++) {
                    if (0<this.operations.addTo(pack(x, z), (byte) 1))//Load point
                        throw new IllegalStateException();
                }
                int nz = this.centerZ-d;//Point to rem
                for (int z = nz + (sDelta<0?(delta+1):0); z < nz + (sDelta<0?1:delta); z++) {
                    if (this.operations.addTo(pack(x, z), (byte) -1)<0)//Unload point
                        throw new IllegalStateException();
                }
            }
            this.centerZ += delta;
        }
    }

    private void moveX(int delta) {
        if (delta == 0) return;
        //Since +- 1 is the most common operation, fastpath it
        if (delta == -1 || delta == 1) {
            for (int i = 0; i <= this.radius * 2; i++) {
                int z = this.centerZ + i - this.radius;
                //Multiply by the delta since its +-1 it also then makes it the correct orientation
                int d = this.boundDist[i]*delta;
                int px = this.centerX+d+delta;//Point to add (we need to offset by 1 in the mov direction)
                int nx = this.centerX-d;//Point to rem
                if (0<this.operations.addTo(pack(px, z), (byte) 1))//Load point
                    throw new IllegalStateException();
                if (this.operations.addTo(pack(nx, z), (byte) -1)<0)//Unload point
                    throw new IllegalStateException();
            }
            this.centerX += delta;
        } else {
            int sDelta = Integer.signum(delta);
            for (int i = 0; i <= this.radius * 2; i++) {
                int z = this.centerZ + i - this.radius;
                //Multiply by the delta since its +-1 it also then makes it the correct orientation
                int d = this.boundDist[i]*sDelta;
                int px = this.centerX+d;//Point to add (we need to offset by 1 in the mov direction)
                for (int x = px + (sDelta<0?delta:1); x <= px + (sDelta<0?-1:delta); x++) {
                    if (0<this.operations.addTo(pack(x, z), (byte) 1))//Load point
                        throw new IllegalStateException();
                }
                int nx = this.centerX-d;//Point to rem
                for (int x = nx + (sDelta<0?(delta+1):0); x < nx + (sDelta<0?1:delta); x++) {
                    if (this.operations.addTo(pack(x, z), (byte) -1)<0)//Unload point
                        throw new IllegalStateException();
                }
            }
            this.centerX += delta;
        }
    }

    public interface IUpdateConsumer {
        void accept(int x, int z);
    }

    private int distanceSquared(long key) {
        int x = (int) key - this.centerX;
        int z = (int) (key >>> 32) - this.centerZ;
        return x * x + z * z;
    }

    // Counting sort by squared distance. Additions are always inside the
    // current circle. Unloads may be arbitrarily far away after a teleport.
    private void rebuildOrder() {
        Arrays.fill(this.distances, 0);
        var entries = this.operations.long2ByteEntrySet().fastIterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            switch (entry.getByteValue()) {
                case 0 -> entries.remove();
                case 1 -> this.distances[distanceSquared(entry.getLongKey())]++;
                case -1 -> { }
                default -> throw new IllegalStateException("Invalid ring operation");
            }
        }
        int offset = 0;
        for (int i = 0; i < this.distances.length; i++) {
            int count = this.distances[i];
            this.distances[i] = offset;
            offset += count;
        }
        this.limit = this.operations.size();
        if (this.pending.length < this.limit) this.pending = new long[this.limit];
        int tail = this.limit;
        entries = this.operations.long2ByteEntrySet().fastIterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            long key = entry.getLongKey();
            int index = entry.getByteValue() == 1 ? this.distances[distanceSquared(key)]++ : --tail;
            this.pending[index] = key;
        }
        this.cursor = 0;
        this.dirty = false;
    }

    public int process(int budget, IUpdateConsumer onAdd, IUpdateConsumer onRemove) {
        if (budget <= 0 || this.operations.isEmpty()) return 0;
        if (!NEAR_FIRST) {
            int addCount = this.processInMapOrder(budget, (byte) 1, onAdd, onRemove);
            int removeCount = this.processInMapOrder(budget - addCount, (byte) -1, onAdd, onRemove);
            return addCount + removeCount;
        }
        if (this.dirty) rebuildOrder();
        int count = Math.min(budget, this.limit - this.cursor);
        for (int i = 0; i < count; i++) {
            long key = this.pending[this.cursor];
            IUpdateConsumer consumer = this.operations.get(key) == 1 ? onAdd : onRemove;
            consumer.accept((int) key, (int) (key >>> 32));
            this.operations.remove(key);
            this.cursor++;
        }
        return count;
    }

    // The pre-#66 processing, kept for VOXY_NEAR_FIRST=0.
    private int processInMapOrder(int N, byte targetOp, IUpdateConsumer onAdd, IUpdateConsumer onRemove) {
        if (N <= 0) {
            return 0;
        }
        var iter = this.operations.long2ByteEntrySet().fastIterator();
        int processed = 0;
        while (iter.hasNext() && processed < N) {
            var entry = iter.next();
            if (entry.getByteValue()==0) {
                iter.remove();
                continue;
            }
            byte op = entry.getByteValue();
            if (op != 1 && op != -1) {
                throw new IllegalStateException();
            }
            if (op != targetOp) {
                continue;
            }
            processed++;
            boolean isAdd = op == 1;
            long pos = entry.getLongKey();
            int x = (int) (pos&0xFFFFFFFFL);
            int z = (int) ((pos>>>32)&0xFFFFFFFFL);
            if (isAdd) {
                onAdd.accept(x, z);
            } else {
                onRemove.accept(x, z);
            }
            iter.remove();
        }
        return processed;
    }

    private int[] generateBoundingHalfCircleDistance(int radius) {
        var ret = new int[radius*2+1];
        for (int i = -radius; i <= radius; i++) {
            ret[i+radius] = (int)Math.sqrt(radius*radius - i*i);
        }
        return ret;
    }

    public static void main(String[] args) {
        for (int j = 0; j < 50; j++) {
            Random r = new Random((j+18723)*1234);
            var tracker = new RingTracker(r.nextInt(100)+1, 0, 0, true);
            int R = r.nextInt(500);
            for (int i = 0; i < 50_000; i++) {
                int x = r.nextInt(R*2+1)-R;
                int z = r.nextInt(R*2+1)-R;
                tracker.moveCenter(x, z);
            }
            tracker.fillRing(false);
            tracker.process(64, (x,z)->{
                Logger.info("Add:", x,",",z);
            }, (x,z)->{
                Logger.info("Remove:", x,",",z);
            });
        }

    }
}
