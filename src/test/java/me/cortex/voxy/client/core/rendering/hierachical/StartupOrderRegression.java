package me.cortex.voxy.client.core.rendering.hierachical;

import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.rendering.RenderDistanceTracker;
import me.cortex.voxy.client.core.rendering.building.RenderGenerationService;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Queue;

import static org.mockito.Mockito.*;

final class StartupOrderRegression {
    static void mesh() throws Exception {
        var service = mock(Service.class);
        when(service.isLive()).thenReturn(true);
        var manager = mock(ServiceManager.class);
        when(manager.createService(any(), anyLong(), anyString(), any())).thenReturn(service);
        var jobs = new RenderGenerationService(mock(WorldEngine.class), mock(ModelBakerySubsystem.class), manager, false);
        try { jobs.getClass().getMethod("setCamera", double.class, double.class).invoke(jobs, 345, -406); }
        catch (NoSuchMethodException ignored) {}
        long far = WorldEngine.getWorldSectionId(4, 30, 0, -1);
        long near = WorldEngine.getWorldSectionId(0, 11, 2, -13);
        long parent = WorldEngine.getWorldSectionId(4, 0, 0, -1);
        jobs.enqueueTask(far);
        jobs.enqueueTask(near);
        jobs.enqueueTask(parent);
        jobs.enqueueTask(near);
        var field = RenderGenerationService.class.getDeclaredField("taskQueue");
        field.setAccessible(true);
        var queue = (Queue<?>) field.get(jobs);
        if (queue.size() != 3) throw new AssertionError("duplicate queued");
        for (long expected : new long[]{parent, near, far}) {
            var job = queue.remove();
            var key = job.getClass().getDeclaredField("position");
            key.setAccessible(true);
            if (key.getLong(job) != expected) throw new AssertionError("unexpected next job " + WorldEngine.pprintPos(key.getLong(job)));
        }
    }
}
