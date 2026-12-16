package me.cortex.voxy.client.core.rendering.hierachical;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import me.cortex.voxy.client.core.gpu.*;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.client.core.rendering.hierachical.*;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.common.util.MemoryBuffer;
import java.lang.reflect.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import static org.mockito.Mockito.*;

public final class AsyncRegressionTest {
    private static int failures;
    private interface Case { void run() throws Exception; }
    private static void check(String name, Case test) {
        try { test.run(); System.out.println("PASS: " + name); }
        catch (Throwable error) { failures++; System.err.println("FAIL: " + name + ": " + error); }
    }
    private static Field field(String name) throws Exception {
        Field field = AsyncNodeManager.class.getDeclaredField(name); field.setAccessible(true); return field;
    }
    private static AsyncNodeManager manager() throws Exception {
        var data = mock(BasicSectionGeometryData.class);
        when(data.getGeometryCapacityBytes()).thenReturn(100_000_000L);
        when(data.getMaxSectionCount()).thenReturn(32);
        var manager = new AsyncNodeManager(32, data, mock(RenderGenerationService.class));
        var nodes = mock(NodeManager.class);
        when(nodes.getNodeUpdates()).thenReturn(new IntOpenHashSet());
        field("manager").set(manager, nodes);
        return manager;
    }
    public static void main(String[] args) throws Exception {
        var backend = mock(RenderBackend.class);
        when(backend.createComputePipeline(any())).thenReturn(mock(IGpuPipeline.class));
        RenderBackendFactory.set(backend);
        check("local refinement precedes distant mesh jobs", StartupOrderRegression::mesh);
        check("worker can drain a batch before the submitting thread returns", () -> {
            var manager = manager();
            var count = (java.util.concurrent.atomic.AtomicInteger) field("workCounter").get(manager);
            var run = AsyncNodeManager.class.getDeclaredMethod("run");
            run.setAccessible(true);
            // Force the worker to see the second insertion at the earliest legal moment.
            var queue = new ConcurrentLinkedDeque<MemoryBuffer>() {
                int remaining;
                long elapsed;
                @Override public boolean add(MemoryBuffer batch) {
                    super.add(batch);
                    if (size() == 2) {
                        long start = System.nanoTime();
                        try { run.invoke(manager); }
                        catch (ReflectiveOperationException error) { throw new AssertionError(error); }
                        elapsed = (System.nanoTime() - start) / 1_000_000;
                        remaining = count.get();
                    }
                    return true;
                }
            };
            field("requestBatchQueue").set(manager, queue);
            try {
                manager.submitRequestBatch(new MemoryBuffer(8).zero());
                manager.submitRequestBatch(new MemoryBuffer(8).zero());
                System.out.println("overlapping batch drain ms=" + queue.elapsed + ", pending=" + queue.remaining);
                if (queue.remaining != 0 || count.get() != 0 || !queue.isEmpty())
                    throw new AssertionError("worker consumed uncounted requests");
            } finally { manager.stop(); }
        });
        check("renderer handoff wakes a backpressured worker", () -> {
            var manager = manager();
            var results = field("results");
            results.set(manager, field("resultCache1").get(manager));
            field("resultCache1").set(manager, null);
            field("needsWaitForSync").setBoolean(manager, true);
            var worker = (Thread) field("thread").get(manager);
            var cleaner = mock(NodeCleaner.class);
            try {
                manager.submitRequestBatch(new MemoryBuffer(8).zero());
                manager.start();
                long deadline = System.nanoTime() + 3_000_000_000L;
                while (java.util.concurrent.locks.LockSupport.getBlocker(worker) != manager) {
                    if (System.nanoTime() > deadline) throw new AssertionError("worker did not wait for handoff");
                    Thread.sleep(1);
                }
                manager.tick(null, cleaner);
                while (results.get(manager) == null) {
                    if (System.nanoTime() > deadline) throw new AssertionError("missed renderer wakeup");
                    Thread.sleep(1);
                }
                manager.tick(null, cleaner);
                if (manager.hasWork()) throw new AssertionError("stale publication");
            } finally { manager.stop(); }
        });
        if (failures != 0) throw new AssertionError(failures + " failed checks");
    }
}
