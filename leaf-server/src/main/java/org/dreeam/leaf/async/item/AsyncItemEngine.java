package org.dreeam.leaf.async.item;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.collisions.CollisionUtil;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.kyori.adventure.util.TriState;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlimeBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.dreeam.leaf.config.modules.async.AsyncItemConfig;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Parallel read-only physics, fluid simulation, and O(N) spatial-grid item merge engine for dropped ItemEntities.
 * Workers compute collisions, fluid vectors, friction, block-effect necessity, and wall-checked merge candidates
 * without mutating ChunkEntitySlices or firing Bukkit events; Main Thread applies results deterministically.
 */
public final class AsyncItemEngine {

    public record MergeCandidateInput(
        int index,
        double x,
        double y,
        double z,
        ItemStack stack,
        @Nullable UUID target,
        boolean mergable,
        boolean due
    ) {
        public MergeCandidateInput(
            int index,
            double x,
            double y,
            double z,
            ItemStack stack,
            @Nullable UUID target,
            boolean mergable
        ) {
            this(index, x, y, z, stack, target, mergable, mergable);
        }
    }

    public static final class PendingItemResult {
        boolean fallbackMain;
        boolean despawn;
        boolean didMove;
        double newX;
        double newY;
        double newZ;
        double preFxVx;
        double preFxVy;
        double preFxVz;
        float friction = 0.98F;
        double postPushX;
        double postPushY;
        double postPushZ;
        boolean onGround;
        boolean horizontalCollision;
        boolean verticalCollision;
        boolean verticalCollisionBelow;
        boolean inWater;
        double waterHeight;
        boolean playSplash;
        boolean needsFluidSync;
        boolean needsBlockEffects;
        double origDeltaX;
        double origDeltaY;
        double origDeltaZ;
    }

    public static final class WorkerCollisionScratch {
        final List<VoxelShape> voxels = new ArrayList<>(16);
        final List<AABB> aabbs = new ArrayList<>(16);
        final List<AABB> entityAABBs = new ArrayList<>(4);
        public final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

        public void clear() {
            this.voxels.clear();
            this.aabbs.clear();
            this.entityAABBs.clear();
        }
    }

    private static final ThreadLocal<WorkerCollisionScratch> SCRATCH = ThreadLocal.withInitial(WorkerCollisionScratch::new);

    private AsyncItemEngine() {
    }

    public static void tickItemsParallel(ServerLevel level, EntityTickList entityTickList, long gameTime) {
        final AsyncItemExecutor executor = AsyncItemConfig.getExecutor();
        final List<ItemEntity> allItems = new ObjectArrayList<>();
        final List<ItemEntity> eligible = new ObjectArrayList<>();

        final TickRateManager tickRateManager = level.tickRateManager();
        final Long2IntOpenHashMap chunkCounts = new Long2IntOpenHashMap();
        final Long2ObjectOpenHashMap<ItemEntity> chunkRepresentative = new Long2ObjectOpenHashMap<>();
        final int[] totalStackItems = new int[1];

        entityTickList.forEach(entity -> {
            if (entity instanceof ItemEntity item && !item.isRemoved()) {
                allItems.add(item);
                totalStackItems[0] += Math.max(0, item.getItem().getCount());
                int cx = item.blockPosition().getX() >> 4;
                int cz = item.blockPosition().getZ() >> 4;
                long ckey = CoordinateUtils.getChunkKey(cx, cz);
                chunkCounts.addTo(ckey, 1);
                chunkRepresentative.putIfAbsent(ckey, item);

                if (isEligibleForAsync(item, tickRateManager)) {
                    eligible.add(item);
                }
            }
        });

        String worldName = level.getWorld().getName();
        AsyncItemExecutor.WorldSnapshot snapshot = computeWorldHotspot(worldName, allItems.size(), totalStackItems[0], chunkCounts, chunkRepresentative);

        if (!AsyncItemConfig.enabled || executor == null) {
            AsyncItemExecutor.recordSequentialFallbackWorld(MinecraftServer.currentTick, worldName, 0L, 0, snapshot);
            return;
        }

        if (eligible.size() < AsyncItemConfig.minItemsForParallel) {
            executor.getStats().recordWorldTick(
                MinecraftServer.currentTick,
                worldName,
                false,
                0L,
                0L,
                0,
                0,
                1,
                0L,
                0L,
                0,
                snapshot
            );
            return;
        }

        final int count = eligible.size();
        final PendingItemResult[] results = new PendingItemResult[count];
        for (int i = 0; i < count; i++) {
            results[i] = new PendingItemResult();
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
            WorkerCollisionScratch scratch = SCRATCH.get();
            for (int i = from; i < to; i++) {
                computeSingleItem(level, eligible.get(i), results[i], scratch);
            }
            workerBusyNanos.addAndGet(System.nanoTime() - t0);
        });

        int[] mergePartners = null;
        if (AsyncItemConfig.parallelMerge && count >= 2) {
            long mergeSolveStart = System.nanoTime();
            List<MergeCandidateInput> mergeInputs = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                ItemEntity item = eligible.get(i);
                PendingItemResult res = results[i];
                if (res.fallbackMain || res.despawn) {
                    mergeInputs.add(new MergeCandidateInput(i, item.getX(), item.getY(), item.getZ(), ItemStack.EMPTY, null, false));
                    continue;
                }
                double px = res.didMove ? res.newX : item.getX();
                double py = res.didMove ? res.newY : item.getY();
                double pz = res.didMove ? res.newZ : item.getZ();
                boolean movedBlock = Mth.floor(item.getX()) != Mth.floor(px)
                    || Mth.floor(item.getY()) != Mth.floor(py)
                    || Mth.floor(item.getZ()) != Mth.floor(pz);
                int interval = movedBlock ? 2 : 40;
                boolean isMergable = item.isMergable();
                boolean dueForMerge = isMergable && (((item.tickCount + 1) % interval) == 0);
                mergeInputs.add(new MergeCandidateInput(i, px, py, pz, item.getItem(), item.target, isMergable, dueForMerge));
            }
            mergePartners = solveSpatialMerges(
                executor,
                mergeInputs,
                level.spigotConfig.itemMerge,
                level.paperConfig().fixes.fixItemsMergingThroughWalls,
                level
            );
            workerBusyNanos.addAndGet(System.nanoTime() - mergeSolveStart);
        }

        long parallelEnd = System.nanoTime();
        long commitStart = System.nanoTime();
        int fallbacks = 0;
        int mergesApplied = 0;

        final boolean trackChunkLoad = org.dreeam.leaf.async.ChunkLoadProfiler.isTrackingEnabled();
        for (int i = 0; i < count; i++) {
            ItemEntity item = eligible.get(i);
            PendingItemResult res = results[i];
            if (res.fallbackMain) {
                fallbacks++;
                continue;
            }
            long cStart = trackChunkLoad ? System.nanoTime() : 0L;
            item.leaf$lastAsyncTickGameTime = gameTime;
            item.leaf$applyAsyncPhysicsCommit(
                res.didMove,
                res.newX,
                res.newY,
                res.newZ,
                res.preFxVx,
                res.preFxVy,
                res.preFxVz,
                res.friction,
                res.postPushX,
                res.postPushY,
                res.postPushZ,
                res.onGround,
                res.horizontalCollision,
                res.verticalCollision,
                res.verticalCollisionBelow,
                res.inWater,
                res.waterHeight,
                res.playSplash,
                res.needsFluidSync,
                res.needsBlockEffects,
                res.despawn,
                res.origDeltaX,
                res.origDeltaY,
                res.origDeltaZ
            );
            if (trackChunkLoad) {
                long ck = CoordinateUtils.getChunkKey(Mth.floor(item.getX()) >> 4, Mth.floor(item.getZ()) >> 4);
                org.dreeam.leaf.async.ChunkLoadProfiler.recordEntityNanos(ck, System.nanoTime() - cStart);
            }
        }

        if (mergePartners != null) {
            final double radius = level.spigotConfig.itemMerge;
            final boolean horizOnly = level.paperConfig().entities.behavior.onlyMergeItemsHorizontally;
            final double vertRadius = horizOnly ? 0.0D : Math.max(0.0D, radius - 0.5D);
            final double xReach = radius + 0.25D;
            final double yReach = vertRadius + 0.25D;
            final double zReach = radius + 0.25D;
            final boolean fixThroughWalls = level.paperConfig().fixes.fixItemsMergingThroughWalls;
            final int[] sinkRedirect = new int[count];
            Arrays.fill(sinkRedirect, -1);

            for (int i = 0; i < count; i++) {
                int targetIdx = mergePartners[i];
                if (targetIdx < 0 || targetIdx == i) {
                    continue;
                }
                ItemEntity origin = eligible.get(i);
                if (origin.isRemoved() || !origin.isMergable()) {
                    continue;
                }

                int destIdx = targetIdx;
                int redirectHops = 0;
                while (sinkRedirect[destIdx] >= 0 && sinkRedirect[destIdx] != destIdx && ++redirectHops < count) {
                    destIdx = sinkRedirect[destIdx];
                }
                ItemEntity dest = eligible.get(destIdx);
                if (dest == origin) {
                    continue;
                }

                if (dest.isRemoved() || !dest.isMergable() || !ItemEntity.areMergable(dest.getItem(), origin.getItem())) {
                    sinkRedirect[targetIdx] = i;
                    if (destIdx != targetIdx) {
                        sinkRedirect[destIdx] = i;
                    }
                    continue;
                }

                if (destIdx != targetIdx) {
                    if (Math.abs(origin.getX() - dest.getX()) > xReach
                        || Math.abs(origin.getY() - dest.getY()) > yReach
                        || Math.abs(origin.getZ() - dest.getZ()) > zReach) {
                        sinkRedirect[targetIdx] = i;
                        continue;
                    }
                    if (fixThroughWalls && level.clipDirect(origin.position(), dest.position(), net.minecraft.world.phys.shapes.CollisionContext.empty()) == net.minecraft.world.phys.HitResult.Type.BLOCK) {
                        sinkRedirect[targetIdx] = i;
                        continue;
                    }
                }

                int beforeOriginCount = origin.getItem().getCount();
                int beforeDestCount = dest.getItem().getCount();
                origin.mergeWithTarget(dest);
                if (origin.isRemoved() || origin.getItem().getCount() != beforeOriginCount || dest.getItem().getCount() != beforeDestCount) {
                    mergesApplied++;
                } else if (!dest.isMergable()) {
                    sinkRedirect[targetIdx] = i;
                }
            }
        }

        long commitEnd = System.nanoTime();
        long parallelNanos = parallelEnd - parallelStart;
        long mergeCommitNanos = commitEnd - commitStart;

        executor.getStats().recordWorldTick(
            MinecraftServer.currentTick,
            worldName,
            true,
            workerBusyNanos.get() + mergeCommitNanos,
            parallelNanos + mergeCommitNanos,
            count,
            mergesApplied,
            countUniqueThreads(threadsUsed),
            parallelNanos,
            mergeCommitNanos,
            fallbacks,
            snapshot
        );
    }

    private static boolean isEligibleForAsync(ItemEntity item, TickRateManager tickRateManager) {
        if (tickRateManager.isEntityFrozen(item)) {
            return false;
        }
        return item.leaf$isAsyncEligible(io.papermc.paper.entity.activation.ActivationRange.checkIfActive(item));
    }

    private static void computeSingleItem(ServerLevel level, ItemEntity item, PendingItemResult res, WorkerCollisionScratch scratch) {
        try {
            final double x = item.getX();
            final double y = item.getY();
            final double z = item.getZ();
            final Vec3 initialVel = item.getDeltaMovement();
            res.origDeltaX = initialVel.x;
            res.origDeltaY = initialVel.y;
            res.origDeltaZ = initialVel.z;

            final int chunkX = Mth.floor(x) >> 4;
            final int chunkZ = Mth.floor(z) >> 4;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (level.getChunkIfLoadedImmediately(chunkX + dx, chunkZ + dz) == null) {
                        res.fallbackMain = true;
                        return;
                    }
                }
            }

            final AABB currentBox = item.getBoundingBox();
            // 1. noPhysics check (mirrors !level.noCollision(item, box.deflate(1e-7)))
            scratch.clear();
            final AABB deflated = currentBox.deflate(1.0E-7D);
            CollisionUtil.getCollisionsForBlocksOrWorldBorder(
                level, item, deflated, scratch.voxels, scratch.aabbs,
                CollisionUtil.COLLISION_FLAG_CHECK_BORDER, null
            );
            if (!scratch.voxels.isEmpty() || !scratch.aabbs.isEmpty()) {
                // Embedded in solid block -> let Vanilla moveTowardsClosestSpace handle it cleanly
                scratch.clear();
                res.fallbackMain = true;
                return;
            }
            scratch.clear();

            // 2. Fluid state scan at initial position (mirrors Entity.baseTick water push)
            FluidScan preFluid = scanFluidsReadOnly(level, item, currentBox.deflate(1.0E-3D), initialVel.x, initialVel.y, initialVel.z, scratch.mutablePos);
            if (preFluid.inLava) {
                res.fallbackMain = true;
                return;
            }

            double vx = initialVel.x + preFluid.pushX;
            double vy = initialVel.y + preFluid.pushY;
            double vz = initialVel.z + preFluid.pushZ;

            // 3. ItemEntity buoyancy / gravity step
            if (preFluid.inWater && preFluid.waterHeight > 0.1F) {
                vx *= 0.99D;
                vy = vy * 0.99D + (vy < 0.06F ? 5.0E-4D : 0.0D);
                vz *= 0.99D;
            } else if (!item.isNoGravity()) {
                vy -= 0.04D;
            }

            // 4. Conditional Move
            final boolean onGroundNow = item.onGround();
            final boolean shouldMove = !onGroundNow
                || (vx * vx + vz * vz) > 1.0E-5F
                || vy > 1.0E-5D
                || ((item.tickCount + item.getId()) % 4 == 0);

            double nx = x;
            double ny = y;
            double nz = z;
            boolean newOnGround = onGroundNow;
            boolean horizCol = false;
            boolean vertCol = false;
            boolean vertColBelow = false;
            float friction = 0.98F;

            if (shouldMove) {
                res.didMove = true;
                Vec3 movement = new Vec3(vx, vy, vz);
                Vec3 collided;
                if (vx == 0.0D && vy == 0.0D && vz == 0.0D) {
                    collided = Vec3.ZERO;
                } else {
                    AABB expanded = (vx == 0.0D && vz == 0.0D)
                        ? (vy < 0.0D ? CollisionUtil.cutDownwards(currentBox, vy) : CollisionUtil.cutUpwards(currentBox, vy))
                        : currentBox.expandTowards(movement);
                    CollisionUtil.getEntityHardCollisions(level, item, expanded, scratch.entityAABBs, 0, null);
                    CollisionUtil.getCollisionsForBlocksOrWorldBorder(
                        level, item, expanded, scratch.voxels, scratch.aabbs,
                        CollisionUtil.COLLISION_FLAG_CHECK_BORDER, null
                    );
                    if (!scratch.entityAABBs.isEmpty()) {
                        scratch.aabbs.addAll(scratch.entityAABBs);
                    }
                    collided = CollisionUtil.performCollisions(movement, currentBox, scratch.voxels, scratch.aabbs);
                    scratch.clear();
                }

                double distSqr = collided.lengthSqr();
                if (distSqr > 1.0E-7D || movement.lengthSqr() - distSqr < 1.0E-7D) {
                    nx = x + collided.x;
                    ny = y + collided.y;
                    nz = z + collided.z;
                }

                boolean colX = !Mth.equal(movement.x, collided.x);
                boolean colZ = !Mth.equal(movement.z, collided.z);
                horizCol = colX || colZ;
                vertCol = movement.y != collided.y;
                vertColBelow = vertCol && movement.y < 0.0D;
                newOnGround = vertColBelow;

                if (vertCol) {
                    scratch.mutablePos.set(Mth.floor(nx), Mth.floor(ny - 0.2D), Mth.floor(nz));
                    LevelChunk legacyChunk = level.chunkSource.fullChunksNonSync.get(CoordinateUtils.getChunkKey(scratch.mutablePos.getX() >> 4, scratch.mutablePos.getZ() >> 4));
                    if (legacyChunk == null) {
                        res.fallbackMain = true;
                        return;
                    }
                    var legacyBlock = legacyChunk.getBlockState(scratch.mutablePos).getBlock();
                    if (legacyBlock instanceof SlimeBlock || legacyBlock instanceof BedBlock) {
                        res.fallbackMain = true;
                        return;
                    }
                }

                float speedFactor = readBlockSpeedFactor(level, nx, ny, nz, scratch.mutablePos);
                Vec3 postColVel = resolvePostCollisionVelocity(vx, vy, vz, colX, vertCol, colZ, speedFactor);
                vx = postColVel.x;
                vy = postColVel.y;
                vz = postColVel.z;

                if (item.frictionState == TriState.FALSE) {
                    friction = 1.0F;
                } else if (newOnGround) {
                    scratch.mutablePos.set(Mth.floor(nx), Mth.floor(ny - 0.999999D), Mth.floor(nz));
                    LevelChunk belowChunk = level.chunkSource.fullChunksNonSync.get(CoordinateUtils.getChunkKey(scratch.mutablePos.getX() >> 4, scratch.mutablePos.getZ() >> 4));
                    if (belowChunk == null) {
                        res.fallbackMain = true;
                        return;
                    }
                    friction = belowChunk.getBlockState(scratch.mutablePos).getBlock().getFriction() * 0.98F;
                }
            }

            // Always check block effects (even when resting) so Soul Sand / Bubble Columns lift items immediately
            AABB targetBox = currentBox.move(nx - x, ny - y, nz - z);
            res.needsBlockEffects = checkNeedsBlockEffects(level, targetBox, scratch.mutablePos);

            // 5. Post-move fluid scan (mirrors ItemEntity.tick line 213)
            AABB postBox = targetBox.deflate(1.0E-3D);
            FluidScan postFluid = scanFluidsReadOnly(level, item, postBox, vx, vy, vz, scratch.mutablePos);
            if (postFluid.inLava) {
                res.fallbackMain = true;
                return;
            }

            res.newX = nx;
            res.newY = ny;
            res.newZ = nz;
            res.preFxVx = vx;
            res.preFxVy = vy;
            res.preFxVz = vz;
            res.friction = friction;
            res.postPushX = postFluid.pushX;
            res.postPushY = postFluid.pushY;
            res.postPushZ = postFluid.pushZ;
            res.onGround = newOnGround;
            res.horizontalCollision = horizCol;
            res.verticalCollision = vertCol;
            res.verticalCollisionBelow = vertColBelow;
            res.inWater = postFluid.inWater;
            res.waterHeight = postFluid.waterHeight;
            res.playSplash = !item.wasTouchingWater && preFluid.inWater && !item.leaf$isFirstTick();
            res.needsFluidSync = postFluid.inWater;

            int nextAge = item.age != -32768 ? item.age + 1 : item.age;
            res.despawn = nextAge >= item.despawnRate();
        } catch (Throwable t) {
            scratch.clear();
            res.fallbackMain = true;
        }
    }

    public static Vec3 resolvePostCollisionVelocity(
        double vx,
        double vy,
        double vz,
        boolean collidedX,
        boolean collidedY,
        boolean collidedZ,
        float blockSpeedFactor
    ) {
        double outX = collidedX ? 0.0D : vx;
        double outY = collidedY ? 0.0D : vy;
        double outZ = collidedZ ? 0.0D : vz;
        if (blockSpeedFactor < 1.0F - 1.0E-6F || blockSpeedFactor > 1.0F + 1.0E-6F) {
            outX *= blockSpeedFactor;
            outZ *= blockSpeedFactor;
        }
        return new Vec3(outX, outY, outZ);
    }

    public static Vec3 finalizeVelocityAfterEffects(
        double curVx,
        double curVy,
        double curVz,
        boolean didMove,
        boolean onGround,
        float friction,
        double postPushX,
        double postPushY,
        double postPushZ
    ) {
        double vx = curVx;
        double vy = curVy;
        double vz = curVz;
        if (didMove) {
            vx *= friction;
            vy *= 0.98D;
            vz *= friction;
            if (onGround && vy < 0.0D) {
                vy *= -0.5D;
            }
        }
        return new Vec3(vx + postPushX, vy + postPushY, vz + postPushZ);
    }

    private static float readBlockSpeedFactor(ServerLevel level, double x, double y, double z, BlockPos.MutableBlockPos pos) {
        pos.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        LevelChunk chunk = level.chunkSource.fullChunksNonSync.get(CoordinateUtils.getChunkKey(pos.getX() >> 4, pos.getZ() >> 4));
        if (chunk == null) {
            return 1.0F;
        }
        BlockState atState = chunk.getBlockState(pos);
        float factor = atState.getBlock().getSpeedFactor();
        if (factor == 1.0F && !atState.is(Blocks.WATER) && !atState.is(Blocks.BUBBLE_COLUMN)) {
            pos.set(Mth.floor(x), Mth.floor(y - 0.500001D), Mth.floor(z));
            LevelChunk belowChunk = level.chunkSource.fullChunksNonSync.get(CoordinateUtils.getChunkKey(pos.getX() >> 4, pos.getZ() >> 4));
            if (belowChunk != null) {
                return belowChunk.getBlockState(pos).getBlock().getSpeedFactor();
            }
        }
        return factor;
    }

    public record FluidScan(boolean inWater, boolean inLava, double waterHeight, double pushX, double pushY, double pushZ) {
    }

    public static FluidScan scanFluidsReadOnly(
        ServerLevel level,
        Entity item,
        AABB boundingBox,
        double curVx,
        double curVy,
        double curVz,
        BlockPos.MutableBlockPos mutablePos
    ) {
        final int minSection = WorldUtil.getMinSection(level);
        final int maxSection = WorldUtil.getMaxSection(level);
        final int minX = Mth.floor(boundingBox.minX);
        final int minY = Math.max(minSection << 4, Mth.floor(boundingBox.minY));
        final int minZ = Mth.floor(boundingBox.minZ);
        final int maxX = Mth.ceil(boundingBox.maxX) - 1;
        final int maxY = Math.min((maxSection << 4) | 15, Mth.ceil(boundingBox.maxY) - 1);
        final int maxZ = Mth.ceil(boundingBox.maxZ) - 1;

        if (minY > maxY || minX > maxX || minZ > maxZ) {
            return new FluidScan(false, false, 0.0D, 0.0D, 0.0D, 0.0D);
        }

        final ServerChunkCache chunkSource = level.chunkSource;
        final int minChunkX = minX >> 4;
        final int maxChunkX = maxX >> 4;
        final int minChunkZ = minZ >> 4;
        final int maxChunkZ = maxZ >> 4;
        final int chunkLenX = maxChunkX - minChunkX + 1;
        final int chunkOffset = -(minChunkX + chunkLenX * minChunkZ);

        LevelChunkSection[][] sections = new LevelChunkSection[chunkLenX * (maxChunkZ - minChunkZ + 1)][];
        for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
            for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                LevelChunk chunk = chunkSource.fullChunksNonSync.get(CoordinateUtils.getChunkKey(cx, cz));
                if (chunk == null) {
                    return new FluidScan(false, false, 0.0D, 0.0D, 0.0D, 0.0D);
                }
                sections[cx + chunkLenX * cz + chunkOffset] = chunk.getSections();
            }
        }

        boolean inWater = false;
        double maxWaterDiff = 0.0D;
        double pushX = 0.0D;
        double pushY = 0.0D;
        double pushZ = 0.0D;
        int totalPushes = 0;

        for (int bx = minX; bx <= maxX; bx++) {
            for (int by = minY; by <= maxY; by++) {
                for (int bz = minZ; bz <= maxZ; bz++) {
                    LevelChunkSection section = sections[(bx >> 4) + chunkLenX * (bz >> 4) + chunkOffset][(by >> 4) - minSection];
                    if (section.fluidCount <= 0) {
                        continue;
                    }
                    FluidState fluidState = section.states.get((bx & 15) | ((bz & 15) << 4) | ((by & 15) << 8)).getFluidState();
                    if (fluidState.isEmpty()) {
                        continue;
                    }
                    if (fluidState.is(FluidTags.LAVA)) {
                        return new FluidScan(inWater, true, maxWaterDiff, 0.0D, 0.0D, 0.0D);
                    }
                    if (!fluidState.is(FluidTags.WATER)) {
                        continue;
                    }
                    mutablePos.set(bx, by, bz);
                    double height = by + (double) fluidState.getHeight(level, mutablePos);
                    double diff = height - boundingBox.minY;
                    if (diff < 0.0D) {
                        continue;
                    }
                    inWater = true;
                    maxWaterDiff = Math.max(maxWaterDiff, diff);
                    totalPushes++;
                    Vec3 flow = fluidState.getFlow(level, mutablePos);
                    if (maxWaterDiff < 0.4D) {
                        pushX += flow.x * maxWaterDiff;
                        pushY += flow.y * maxWaterDiff;
                        pushZ += flow.z * maxWaterDiff;
                    } else {
                        pushX += flow.x;
                        pushY += flow.y;
                        pushZ += flow.z;
                    }
                }
            }
        }

        if (totalPushes == 0 || (pushX == 0.0D && pushY == 0.0D && pushZ == 0.0D)) {
            return new FluidScan(inWater, false, maxWaterDiff, 0.0D, 0.0D, 0.0D);
        }

        double inv = 1.0D / totalPushes;
        double px = pushX * inv;
        double py = pushY * inv;
        double pz = pushZ * inv;
        double len = Math.sqrt(px * px + py * py + pz * pz);
        if (len > 1.0E-4D) {
            px /= len;
            py /= len;
            pz /= len;
        } else {
            px = 0.0D;
            py = 0.0D;
            pz = 0.0D;
        }

        px *= 0.014D;
        py *= 0.014D;
        pz *= 0.014D;
        double scaledLen = Math.sqrt(px * px + py * py + pz * pz);
        if (Math.abs(curVx) < 0.003D && Math.abs(curVz) < 0.003D && scaledLen > 0.0D && scaledLen < 0.0045000000000000005D) {
            double mul = 0.0045000000000000005D / scaledLen;
            px *= mul;
            py *= mul;
            pz *= mul;
        }
        return new FluidScan(true, false, maxWaterDiff, px, py, pz);
    }

    private static boolean checkNeedsBlockEffects(ServerLevel level, AABB box, BlockPos.MutableBlockPos pos) {
        int minX = Mth.floor(box.minX + 1.0E-7D);
        int minY = Mth.floor(box.minY + 1.0E-7D);
        int minZ = Mth.floor(box.minZ + 1.0E-7D);
        int maxX = Mth.floor(box.maxX - 1.0E-7D);
        int maxY = Mth.floor(box.maxY - 1.0E-7D);
        int maxZ = Mth.floor(box.maxZ - 1.0E-7D);
        for (int bx = minX; bx <= maxX; bx++) {
            for (int by = minY; by <= maxY; by++) {
                for (int bz = minZ; bz <= maxZ; bz++) {
                    LevelChunk chunk = level.chunkSource.fullChunksNonSync.get(CoordinateUtils.getChunkKey(bx >> 4, bz >> 4));
                    if (chunk == null) {
                        return true;
                    }
                    pos.set(bx, by, bz);
                    BlockState state = chunk.getBlockState(pos);
                    if (state.isAir() || state.is(Blocks.WATER)) {
                        continue;
                    }
                    if (!state.isCollisionShapeFullBlock(level, pos)
                        || state.is(Blocks.MAGMA_BLOCK)
                        || state.is(Blocks.SLIME_BLOCK)
                        || state.is(Blocks.HONEY_BLOCK)
                        || state.is(Blocks.SOUL_SAND)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Solves item merge pairs across all worker threads using an O(N) 3D spatial hash grid.
     * Returns an array of length {@code inputs.size()} where {@code result[i] >= 0} means item {@code i}
     * proposes merging into item {@code result[i]} deterministically without cycles.
     */
    public static int[] solveSpatialMerges(
        AsyncItemExecutor executor,
        List<MergeCandidateInput> inputs,
        double radius,
        boolean fixThroughWalls,
        @Nullable ServerLevel level
    ) {
        final int n = inputs.size();
        final int[] partners = new int[n];
        Arrays.fill(partners, -1);
        if (n < 2) {
            return partners;
        }

        final double cellSize = Math.max(1.0D, radius * 2.0D);
        final boolean horizOnly = level != null && level.paperConfig().entities.behavior.onlyMergeItemsHorizontally;
        final double vertRadius = horizOnly ? 0.0D : Math.max(0.0D, radius - 0.5D);
        final double xReach = radius + 0.25D;
        final double yReach = vertRadius + 0.25D;
        final double zReach = radius + 0.25D;

        final Long2ObjectOpenHashMap<List<MergeCandidateInput>> grid = new Long2ObjectOpenHashMap<>(n);
        for (int i = 0; i < n; i++) {
            MergeCandidateInput item = inputs.get(i);
            if (!item.mergable() || item.stack().isEmpty() || item.stack().getCount() >= item.stack().getMaxStackSize()) {
                continue;
            }
            int gx = Mth.floor(item.x() / cellSize);
            int gy = Mth.floor(item.y() / cellSize);
            int gz = Mth.floor(item.z() / cellSize);
            long cellKey = packGridCell(gx, gy, gz);
            grid.computeIfAbsent(cellKey, k -> new ArrayList<>(4)).add(item);
        }

        final int shardTarget = executor.pool().recommendedShardTarget(n, 8);
        if (shardTarget <= 1 || n < AsyncItemConfig.minItemsForParallel) {
            solveMergeRange(inputs, 0, n, grid, cellSize, xReach, yReach, zReach, fixThroughWalls, level, partners);
            return partners;
        }

        final int batch = Math.max(1, (n + shardTarget - 1) / shardTarget);
        final int shards = (n + batch - 1) / batch;
        executor.pool().invokeBatch(shards, s -> {
            int from = s * batch;
            int to = Math.min(n, from + batch);
            solveMergeRange(inputs, from, to, grid, cellSize, xReach, yReach, zReach, fixThroughWalls, level, partners);
        });
        return partners;
    }

    private static void solveMergeRange(
        List<MergeCandidateInput> inputs,
        int from,
        int to,
        Long2ObjectOpenHashMap<List<MergeCandidateInput>> grid,
        double cellSize,
        double xReach,
        double yReach,
        double zReach,
        boolean fixThroughWalls,
        @Nullable ServerLevel level,
        int[] partners
    ) {
        for (int i = from; i < to; i++) {
            MergeCandidateInput a = inputs.get(i);
            if (!a.mergable() || a.stack().isEmpty() || a.stack().getCount() >= a.stack().getMaxStackSize()) {
                continue;
            }

            int gx = Mth.floor(a.x() / cellSize);
            int gy = Mth.floor(a.y() / cellSize);
            int gz = Mth.floor(a.z() / cellSize);
            int bestPartner = -1;

            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        List<MergeCandidateInput> bucket = grid.get(packGridCell(gx + dx, gy + dy, gz + dz));
                        if (bucket == null) {
                            continue;
                        }
                        for (int bIdx = 0, len = bucket.size(); bIdx < len; bIdx++) {
                            MergeCandidateInput b = bucket.get(bIdx);
                            if (b.index() == a.index()) {
                                continue;
                            }
                            if (Math.abs(a.x() - b.x()) > xReach || Math.abs(a.y() - b.y()) > yReach || Math.abs(a.z() - b.z()) > zReach) {
                                continue;
                            }
                            if (!a.due() && !b.due()) {
                                continue;
                            }
                            if (!Objects.equals(a.target(), b.target()) || !ItemEntity.areMergable(a.stack(), b.stack())) {
                                continue;
                            }
                            // Strictly acyclic deterministic direction: smaller stack merges into larger; ties broken by higher index -> lower index
                            int ca = a.stack().getCount();
                            int cb = b.stack().getCount();
                            if (ca > cb || (ca == cb && a.index() < b.index())) {
                                continue;
                            }
                            if (fixThroughWalls && level != null) {
                                HitResult.Type hit = level.clipDirect(
                                    new Vec3(a.x(), a.y(), a.z()),
                                    new Vec3(b.x(), b.y(), b.z()),
                                    net.minecraft.world.phys.shapes.CollisionContext.empty()
                                );
                                if (hit == HitResult.Type.BLOCK) {
                                    continue;
                                }
                            }
                            if (bestPartner == -1 || b.index() < bestPartner) {
                                bestPartner = b.index();
                            }
                        }
                    }
                }
            }
            partners[i] = bestPartner;
        }
    }

    public static Vec3 collideWithBlocksReadOnly(
        ServerLevel level,
        Entity entity,
        AABB currentBox,
        Vec3 movement,
        WorkerCollisionScratch scratch
    ) {
        if (movement.x == 0.0D && movement.y == 0.0D && movement.z == 0.0D) {
            return Vec3.ZERO;
        }
        AABB expanded = (movement.x == 0.0D && movement.z == 0.0D)
            ? (movement.y < 0.0D ? CollisionUtil.cutDownwards(currentBox, movement.y) : CollisionUtil.cutUpwards(currentBox, movement.y))
            : currentBox.expandTowards(movement);
        CollisionUtil.getEntityHardCollisions(level, entity, expanded, scratch.entityAABBs, 0, null);
        CollisionUtil.getCollisionsForBlocksOrWorldBorder(
            level, entity, expanded, scratch.voxels, scratch.aabbs,
            CollisionUtil.COLLISION_FLAG_CHECK_BORDER, null
        );
        if (!scratch.entityAABBs.isEmpty()) {
            scratch.aabbs.addAll(scratch.entityAABBs);
        }
        Vec3 collided = CollisionUtil.performCollisions(movement, currentBox, scratch.voxels, scratch.aabbs);
        scratch.clear();
        return collided;
    }

    public static boolean hasBlockCollisionReadOnly(
        ServerLevel level,
        Entity entity,
        AABB box,
        WorkerCollisionScratch scratch
    ) {
        scratch.clear();
        CollisionUtil.getCollisionsForBlocksOrWorldBorder(
            level, entity, box, scratch.voxels, scratch.aabbs,
            CollisionUtil.COLLISION_FLAG_CHECK_BORDER, null
        );
        boolean hasCollision = !scratch.voxels.isEmpty() || !scratch.aabbs.isEmpty();
        scratch.clear();
        return hasCollision;
    }

    public static long packGridCell(int gx, int gy, int gz) {
        return (((long) gx & 0x3FFFFFL) << 42) | (((long) gy & 0xFFFFFL) << 22) | ((long) gz & 0x3FFFFFL);
    }

    private static AsyncItemExecutor.WorldSnapshot computeWorldHotspot(
        String worldName,
        int entityCount,
        int totalStackItems,
        Long2IntOpenHashMap chunkCounts,
        Long2ObjectOpenHashMap<ItemEntity> chunkRepresentative
    ) {
        if (entityCount == 0) {
            return new AsyncItemExecutor.WorldSnapshot(0, 0, 0, "Keine");
        }
        long bestChunk = 0L;
        int bestCount = 0;
        var it = chunkCounts.long2IntEntrySet().fastIterator();
        while (it.hasNext()) {
            var entry = it.next();
            int c = entry.getIntValue();
            if (c > bestCount) {
                bestCount = c;
                bestChunk = entry.getLongKey();
            }
        }
        ItemEntity rep = chunkRepresentative.get(bestChunk);
        String hotspotText;
        if (rep != null) {
            hotspotText = String.format(
                "%s: %d,%d,%d (%d)",
                worldName,
                Mth.floor(rep.getX()),
                Mth.floor(rep.getY()),
                Mth.floor(rep.getZ()),
                bestCount
            );
        } else {
            hotspotText = worldName + " (" + bestCount + ")";
        }
        return new AsyncItemExecutor.WorldSnapshot(entityCount, totalStackItems, bestCount, hotspotText);
    }

    public static int countUniqueThreads(Thread[] threadsUsed) {
        int count = 0;
        for (int i = 0; i < threadsUsed.length; i++) {
            Thread t = threadsUsed[i];
            if (t == null) {
                continue;
            }
            boolean seen = false;
            for (int j = 0; j < i; j++) {
                if (threadsUsed[j] == t) {
                    seen = true;
                    break;
                }
            }
            if (!seen) {
                count++;
            }
        }
        return count;
    }
}
