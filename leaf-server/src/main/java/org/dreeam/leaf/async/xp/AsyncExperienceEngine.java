package org.dreeam.leaf.async.xp;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.dreeam.leaf.async.ChunkLoadProfiler;
import org.dreeam.leaf.async.item.AsyncItemEngine;
import org.dreeam.leaf.config.modules.async.AsyncExperienceConfig;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Parallel read-only physics, player attraction, and O(N) spatial-grid merging for ExperienceOrbs.
 * Reuses block/fluid read-only collision helpers from AsyncItemEngine to eliminate logic duplication.
 */
public final class AsyncExperienceEngine {

    public static final class PendingOrbResult {
        boolean fallbackMain;
        boolean despawn;
        double newX;
        double newY;
        double newZ;
        double velX;
        double velY;
        double velZ;
        boolean onGround;
        boolean verticalCollisionBelow;
        boolean inWater;
        boolean needsBlockEffects;
        @Nullable ServerPlayer nextTarget;
        boolean targetChanged;
    }

    public record OrbMergeCandidate(
        int index,
        int entityId,
        int value,
        int count,
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ,
        boolean due
    ) {
    }

    private static final ThreadLocal<AsyncItemEngine.WorkerCollisionScratch> SCRATCH =
        ThreadLocal.withInitial(AsyncItemEngine.WorkerCollisionScratch::new);

    private AsyncExperienceEngine() {
    }

    public static void tickExperiencesParallel(ServerLevel level, EntityTickList entityTickList, long gameTime) {
        if (!AsyncExperienceConfig.enabled) {
            return;
        }
        AsyncExperienceExecutor executor = AsyncExperienceConfig.getExecutor();
        if (executor == null) {
            return;
        }

        final TickRateManager tickRateManager = level.tickRateManager();
        final List<ExperienceOrb> eligible = new ObjectArrayList<>();
        entityTickList.forEach(entity -> {
            if (entity instanceof ExperienceOrb orb
                && !orb.isRemoved()
                && !tickRateManager.isEntityFrozen(orb)
                && orb.leaf$isAsyncEligible(io.papermc.paper.entity.activation.ActivationRange.checkIfActive(orb))) {
                eligible.add(orb);
            }
        });

        final int count = eligible.size();
        if (count < AsyncExperienceConfig.minOrbsForParallel) {
            return;
        }

        final List<ServerPlayer> levelPlayers = new ArrayList<>(level.players());
        final int groupsPerArea = io.papermc.paper.configuration.GlobalConfiguration.get().misc.xpOrbGroupsPerArea.or(40);

        final PendingOrbResult[] results = new PendingOrbResult[count];
        for (int i = 0; i < count; i++) {
            results[i] = new PendingOrbResult();
        }

        final long parallelStart = System.nanoTime();
        final int workerTarget = executor.pool().recommendedShardTarget(count, 4);
        final int batchSize = Math.max(1, (count + workerTarget - 1) / workerTarget);
        final int shardCount = (count + batchSize - 1) / batchSize;
        final Thread[] threadsUsed = new Thread[shardCount];
        final AtomicLong workerBusyNanos = new AtomicLong();

        executor.pool().invokeBatch(shardCount, shardIdx -> {
            int from = shardIdx * batchSize;
            int to = Math.min(count, from + batchSize);
            long t0 = System.nanoTime();
            threadsUsed[shardIdx] = Thread.currentThread();
            AsyncItemEngine.WorkerCollisionScratch scratch = SCRATCH.get();
            for (int i = from; i < to; i++) {
                computeSingleOrb(level, eligible.get(i), levelPlayers, results[i], scratch);
            }
            workerBusyNanos.addAndGet(System.nanoTime() - t0);
        });

        int[] mergePartners = null;
        if (AsyncExperienceConfig.parallelMerge && count >= 2) {
            long mStart = System.nanoTime();
            List<OrbMergeCandidate> candidates = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                ExperienceOrb orb = eligible.get(i);
                PendingOrbResult res = results[i];
                if (res.fallbackMain || res.despawn) {
                    continue;
                }
                AABB box = orb.getBoundingBox().move(res.newX - orb.getX(), res.newY - orb.getY(), res.newZ - orb.getZ());
                boolean due = ((orb.tickCount + 1) % 20) == 1;
                candidates.add(new OrbMergeCandidate(
                    i, orb.getId(), orb.getValue(), orb.count,
                    box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ, due
                ));
            }
            mergePartners = solveSpatialOrbMerges(candidates, count, groupsPerArea);
            workerBusyNanos.addAndGet(System.nanoTime() - mStart);
        }

        final long parallelEnd = System.nanoTime();
        final long commitStart = System.nanoTime();
        final boolean trackChunkLoad = ChunkLoadProfiler.isTrackingEnabled();
        int fallbacks = 0;
        int mergesApplied = 0;

        for (int i = 0; i < count; i++) {
            ExperienceOrb orb = eligible.get(i);
            PendingOrbResult res = results[i];
            if (res.fallbackMain) {
                fallbacks++;
                continue;
            }
            long cStart = trackChunkLoad ? System.nanoTime() : 0L;
            orb.leaf$lastAsyncTickGameTime = gameTime;
            orb.leaf$applyAsyncExperienceCommit(
                res.newX,
                res.newY,
                res.newZ,
                res.velX,
                res.velY,
                res.velZ,
                res.onGround,
                res.verticalCollisionBelow,
                res.inWater,
                res.needsBlockEffects,
                res.targetChanged,
                res.nextTarget,
                res.despawn
            );
            if (trackChunkLoad) {
                long ck = CoordinateUtils.getChunkKey(Mth.floor(orb.getX()) >> 4, Mth.floor(orb.getZ()) >> 4);
                ChunkLoadProfiler.recordEntityNanos(ck, System.nanoTime() - cStart);
            }
        }

        if (mergePartners != null) {
            for (int i = 0; i < count; i++) {
                int targetIdx = mergePartners[i];
                if (targetIdx < 0 || targetIdx == i) {
                    continue;
                }
                ExperienceOrb dest = eligible.get(i);
                ExperienceOrb src = eligible.get(targetIdx);
                if (dest.isRemoved() || src.isRemoved()) {
                    continue;
                }
                if (dest.leaf$mergeWithTarget(src, groupsPerArea)) {
                    mergesApplied++;
                }
            }
        }

        final long commitEnd = System.nanoTime();
        final long parallelNanos = parallelEnd - parallelStart;
        final long mergeNanos = commitEnd - commitStart;

        executor.getStats().recordTick(
            MinecraftServer.currentTick,
            true,
            workerBusyNanos.get() + mergeNanos,
            parallelNanos + mergeNanos,
            count,
            mergesApplied,
            AsyncItemEngine.countUniqueThreads(threadsUsed),
            parallelNanos,
            mergeNanos,
            fallbacks
        );
    }

    private static void computeSingleOrb(
        ServerLevel level,
        ExperienceOrb orb,
        List<ServerPlayer> levelPlayers,
        PendingOrbResult res,
        AsyncItemEngine.WorkerCollisionScratch scratch
    ) {
        try {
            double x = orb.getX();
            double y = orb.getY();
            double z = orb.getZ();

            int cx = Mth.floor(x) >> 4;
            int cz = Mth.floor(z) >> 4;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (level.getChunkIfLoadedImmediately(cx + dx, cz + dz) == null) {
                        res.fallbackMain = true;
                        return;
                    }
                }
            }

            AABB currentBox = orb.getBoundingBox();
            if (AsyncItemEngine.hasBlockCollisionReadOnly(level, orb, currentBox, scratch)) {
                res.fallbackMain = true;
                return;
            }

            Vec3 initVel = orb.getDeltaMovement();
            AsyncItemEngine.FluidScan preFluid = AsyncItemEngine.scanFluidsReadOnly(
                level, orb, currentBox.deflate(1.0E-3D), initVel.x, initVel.y, initVel.z, scratch.mutablePos
            );
            if (preFluid.inLava()) {
                res.fallbackMain = true;
                return;
            }

            double vx = initVel.x + preFluid.pushX();
            double vy = initVel.y + preFluid.pushY();
            double vz = initVel.z + preFluid.pushZ();

            double eyeHeight = y + orb.getEyeHeight();
            double eyeFluidWater = y + preFluid.waterHeight();
            if (preFluid.inWater() && eyeFluidWater > eyeHeight) {
                vx *= 0.99F;
                vy = Math.min(vy + 5.0E-4F, 0.06F);
                vz *= 0.99F;
            } else if (!orb.isNoGravity()) {
                vy -= 0.03D;
            }

            // Player attraction against read-only snapshot list
            Player prevTarget = orb.leaf$getFollowingPlayer();
            ServerPlayer chosen = null;
            if (prevTarget instanceof ServerPlayer sp
                && !sp.isSpectator()
                && !sp.isDeadOrDying()
                && sp.distanceToSqr(orb) <= 64.0D) {
                chosen = sp;
            } else {
                double bestDistSqr = 64.0D;
                for (int i = 0, len = levelPlayers.size(); i < len; i++) {
                    ServerPlayer sp = levelPlayers.get(i);
                    if (sp.isRemoved() || sp.isSpectator() || sp.isDeadOrDying()) {
                        continue;
                    }
                    double d2 = sp.distanceToSqr(orb);
                    if (d2 < bestDistSqr) {
                        bestDistSqr = d2;
                        chosen = sp;
                    }
                }
            }

            res.nextTarget = chosen;
            res.targetChanged = (chosen != prevTarget);

            if (chosen != null) {
                double dx = chosen.getX() - x;
                double dy = chosen.getY() + chosen.getEyeHeight() / 2.0D - y;
                double dz = chosen.getZ() - z;
                double lenSqr = dx * dx + dy * dy + dz * dz;
                if (lenSqr > 1.0E-12D) {
                    double len = Math.sqrt(lenSqr);
                    double strength = 1.0D - len / 8.0D;
                    if (strength > 0.0D) {
                        double scale = (strength * strength * 0.1D) / len;
                        vx += dx * scale;
                        vy += dy * scale;
                        vz += dz * scale;
                    }
                }
            }

            double preMoveVy = vy;
            Vec3 movement = new Vec3(vx, vy, vz);
            Vec3 collided = AsyncItemEngine.collideWithBlocksReadOnly(level, orb, currentBox, movement, scratch);
            double nx = x + collided.x;
            double ny = y + collided.y;
            double nz = z + collided.z;

            boolean colX = !Mth.equal(movement.x, collided.x);
            boolean colZ = !Mth.equal(movement.z, collided.z);
            boolean colY = !Mth.equal(movement.y, collided.y);
            boolean vertBelow = colY && movement.y < 0.0D;

            if (colX) vx = 0.0D;
            if (colY) vy = 0.0D;
            if (colZ) vz = 0.0D;

            float friction = 0.98F;
            if (vertBelow) {
                scratch.mutablePos.set(Mth.floor(nx), Mth.floor(ny - 0.999999D), Mth.floor(nz));
                var belowChunk = level.chunkSource.fullChunksNonSync.get(
                    CoordinateUtils.getChunkKey(scratch.mutablePos.getX() >> 4, scratch.mutablePos.getZ() >> 4)
                );
                if (belowChunk == null) {
                    res.fallbackMain = true;
                    return;
                }
                friction = belowChunk.getBlockState(scratch.mutablePos).getBlock().getFriction() * 0.98F;
            }

            vx *= friction;
            vy *= 0.98F;
            vz *= friction;
            if (vertBelow && preMoveVy < -0.03D) {
                vy = -preMoveVy * 0.4D;
            }

            AABB targetBox = currentBox.move(nx - x, ny - y, nz - z);
            AsyncItemEngine.FluidScan postFluid = AsyncItemEngine.scanFluidsReadOnly(
                level, orb, targetBox.deflate(1.0E-3D), vx, vy, vz, scratch.mutablePos
            );
            if (postFluid.inLava()) {
                res.fallbackMain = true;
                return;
            }

            res.newX = nx;
            res.newY = ny;
            res.newZ = nz;
            res.velX = vx;
            res.velY = vy;
            res.velZ = vz;
            res.onGround = vertBelow;
            res.verticalCollisionBelow = vertBelow;
            res.inWater = postFluid.inWater();
            res.needsBlockEffects = res.inWater;
            res.despawn = (orb.leaf$getAge() + 1) >= 6000;
        } catch (Throwable t) {
            scratch.clear();
            res.fallbackMain = true;
        }
    }

    public static int[] solveSpatialOrbMerges(List<OrbMergeCandidate> candidates, int totalSize, int groupsPerArea) {
        int[] partners = new int[totalSize];
        java.util.Arrays.fill(partners, -1);
        if (candidates.size() < 2) {
            return partners;
        }

        final double cellSize = 1.5D;
        final Long2ObjectOpenHashMap<List<OrbMergeCandidate>> grid = new Long2ObjectOpenHashMap<>(candidates.size());
        for (int i = 0, len = candidates.size(); i < len; i++) {
            OrbMergeCandidate c = candidates.get(i);
            double cx = (c.minX() + c.maxX()) * 0.5D;
            double cy = (c.minY() + c.maxY()) * 0.5D;
            double cz = (c.minZ() + c.maxZ()) * 0.5D;
            long key = AsyncItemEngine.packGridCell(Mth.floor(cx / cellSize), Mth.floor(cy / cellSize), Mth.floor(cz / cellSize));
            grid.computeIfAbsent(key, ignored -> new ArrayList<>(4)).add(c);
        }

        for (int i = 0, len = candidates.size(); i < len; i++) {
            OrbMergeCandidate dest = candidates.get(i);
            if (!dest.due()) {
                continue;
            }
            double cx = (dest.minX() + dest.maxX()) * 0.5D;
            double cy = (dest.minY() + dest.maxY()) * 0.5D;
            double cz = (dest.minZ() + dest.maxZ()) * 0.5D;
            int gx = Mth.floor(cx / cellSize);
            int gy = Mth.floor(cy / cellSize);
            int gz = Mth.floor(cz / cellSize);

            double infMinX = dest.minX() - 0.5D;
            double infMinY = dest.minY() - 0.5D;
            double infMinZ = dest.minZ() - 0.5D;
            double infMaxX = dest.maxX() + 0.5D;
            double infMaxY = dest.maxY() + 0.5D;
            double infMaxZ = dest.maxZ() + 0.5D;

            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        List<OrbMergeCandidate> bucket = grid.get(AsyncItemEngine.packGridCell(gx + dx, gy + dy, gz + dz));
                        if (bucket == null) {
                            continue;
                        }
                        for (int b = 0, blen = bucket.size(); b < blen; b++) {
                            OrbMergeCandidate src = bucket.get(b);
                            if (src.index() == dest.index() || src.value() != dest.value()) {
                                continue;
                            }
                            if ((src.entityId() - dest.entityId()) % groupsPerArea != 0) {
                                continue;
                            }
                            // Only absorb smaller or higher-index non-due orb to stay acyclic
                            if (src.due() && src.index() < dest.index()) {
                                continue;
                            }
                            if (src.minX() < infMaxX && src.maxX() > infMinX
                                && src.minY() < infMaxY && src.maxY() > infMinY
                                && src.minZ() < infMaxZ && src.maxZ() > infMinZ) {
                                partners[dest.index()] = src.index();
                                break;
                            }
                        }
                        if (partners[dest.index()] >= 0) {
                            break;
                        }
                    }
                    if (partners[dest.index()] >= 0) {
                        break;
                    }
                }
                if (partners[dest.index()] >= 0) {
                    break;
                }
            }
        }
        return partners;
    }
}
