package net.minestom.server.pathfinding.evaluator.types;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minestom.server.collision.Aerodynamics;
import net.minestom.server.collision.BoundingBox;
import net.minestom.server.collision.CollisionUtils;
import net.minestom.server.collision.PhysicsUtils;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.instance.Chunk;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.block.Block;
import net.minestom.server.instance.block.BlockFace;
import net.minestom.server.pathfinding.context.MobContext;
import net.minestom.server.pathfinding.data.Node;
import net.minestom.server.pathfinding.evaluator.NodeEvaluator;
import net.minestom.server.pathfinding.evaluator.result.NodeEvaluationResult;
import net.minestom.server.pathfinding.options.PathfinderOptions;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Ground transitions validated with the runtime collision and stepping implementation.
 * Composite shapes are resolved by physics, rather than reduced to their maximum height.
 * All queries use the complete, possibly offset, mob bounding box.
 *
 * <p>Each simulation tick steers directly toward the destination at up to {@code speed}
 * blocks/tick, retaining the simulated vertical velocity. The navigator must use equivalent
 * steering and jump settings. Walking is attempted first, followed by one jump from the last
 * supported walking position and, if different, one from the source. This is a bounded local
 * reachability test, not an exhaustive search of takeoff positions or air-control policies.
 *
 * <p>The existing evaluator result/path API stores only landing nodes, not movement actions
 * or intermediate stair treads. This evaluator does not change that API or the default evaluator.
 * Instances are immutable and may be shared by concurrent pathfinding requests; block caches
 * belong to a single evaluation and never survive world edits between evaluations.
 */
public final class NewGroundNodeEvaluator implements NodeEvaluator {
    private static final double TOLERANCE = 1e-5;
    private static final Vec SUPPORT_PROBE = new Vec(0, -TOLERANCE, 0);
    private static final NodeEvaluationResult INVALID = new NodeEvaluationResult(NodeEvaluationResult.Status.INVALID_MOVE);
    private static final NodeEvaluationResult VALID = new NodeEvaluationResult(NodeEvaluationResult.Status.VALID_MOVE);

    private final double speed;
    private final double jumpImpulse;
    private final Aerodynamics aerodynamics;
    private final int maxTicks;

    public NewGroundNodeEvaluator() {
        this(0.2, 0.42, new Aerodynamics(0.08, 0.98, 0.98), 80);
    }

    /**
     * @param speed maximum horizontal steering speed in blocks/tick; also determines the
     *              granularity of stair traversal, just as it does for runtime movement
     * @param jumpImpulse initial upward velocity in blocks/tick; zero disables jumping
     * @param aerodynamics runtime gravity and drag (horizontal velocity is steered every tick)
     * @param maxTicks maximum ticks per walking/jumping attempt
     */
    public NewGroundNodeEvaluator(double speed, double jumpImpulse, @NotNull Aerodynamics aerodynamics, int maxTicks) {
        if (!Double.isFinite(speed) || speed <= 0 || !Double.isFinite(jumpImpulse) || jumpImpulse < 0
                || !Double.isFinite(aerodynamics.gravity()) || aerodynamics.gravity() <= 0
                || !Double.isFinite(aerodynamics.verticalAirResistance())
                || aerodynamics.verticalAirResistance() <= 0 || aerodynamics.verticalAirResistance() > 1
                || !Double.isFinite(aerodynamics.horizontalAirResistance())
                || aerodynamics.horizontalAirResistance() < 0 || aerodynamics.horizontalAirResistance() > 1
                || maxTicks <= 0) {
            throw new IllegalArgumentException("Invalid ground movement profile");
        }
        this.speed = speed;
        this.jumpImpulse = jumpImpulse;
        this.aerodynamics = aerodynamics;
        this.maxTicks = maxTicks;
    }

    @Override
    public @Nullable Node getValidStart(@NotNull MobContext mob, @NotNull Point target) {
        // There are no options at this entry point, so never load chunks implicitly.
        final Query query = new Query(mob.instance(), false);
        final Pos start = mob.startPoint().asPos();
        if (!canFit(query, mob.boundingBox(), start) || !supported(query, mob.boundingBox(), start)
                || query.missing) return null;
        return new Node(start, start, target, 0);
    }

    @Override
    public @NotNull NodeEvaluationResult isValidMove(@NotNull Node oldNode, @NotNull Node newNode,
                                                     @NotNull MobContext mob, @NotNull PathfinderOptions options) {
        final Pos start = oldNode.point().asPos();
        final Point target = newNode.point();
        if (horizontalDistance(start, target) > speed * maxTicks + TOLERANCE) return INVALID;
        final Query query = new Query(mob.instance(), options.isAutoLoadChunks());
        final BoundingBox box = mob.boundingBox();
        if (!canFit(query, box, start) || !supported(query, box, start) || query.missing) return INVALID;

        final Pos flatLanding = flatWalk(query, box, start, target);
        if (flatLanding != null) return result(newNode, flatLanding);
        if (query.missing) return INVALID;

        final Attempt walking = simulate(query, mob, start, target, false);
        if (walking.landing != null) return result(newNode, walking.landing);
        if (query.missing || jumpImpulse == 0) return INVALID;

        final Attempt jumping = simulate(query, mob, walking.takeoff, target, true);
        if (jumping.landing != null) return result(newNode, jumping.landing);
        if (query.missing) return INVALID;
        if (!walking.takeoff.samePoint(start)) {
            final Attempt earlyJump = simulate(query, mob, start, target, true);
            if (earlyJump.landing != null) return result(newNode, earlyJump.landing);
        }
        return INVALID;
    }

    /** Common flat terrain needs one body sweep, without per-tick physics or drag calculations. */
    private static @Nullable Pos flatWalk(Query query, BoundingBox box, Pos start, Point target) {
        final double feet = start.y() + box.minY();
        if (feet != Math.rint(feet)) return null;
        final int floorY = (int) feet - 1;
        final int minX = (int) Math.floor(Math.min(start.x(), target.x()) + box.minX());
        final int maxX = (int) Math.floor(Math.max(start.x(), target.x()) + box.maxX() - Vec.EPSILON);
        final int minZ = (int) Math.floor(Math.min(start.z(), target.z()) + box.minZ());
        final int maxZ = (int) Math.floor(Math.max(start.z(), target.z()) + box.maxZ() - Vec.EPSILON);
        // Prove continuous support under the entire swept footprint. Checking only the
        // destination would allow walking over gaps; partial shapes use the slower path.
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                final var shape = query.getBlock(x, floorY, z, Block.Getter.Condition.TYPE).collisionShape();
                if (query.missing || shape.relativeEnd().y() != 1 || !shape.isFaceFull(BlockFace.TOP)) return null;
            }
        }
        final var sweep = CollisionUtils.handlePhysics(query, query.instance.getWorldBorder(), box, start,
                new Vec(target.x() - start.x(), 0, target.z() - start.z()), null, false);
        final Pos landing = sweep.newPosition();
        return !query.missing && horizontalDistance(landing, target) <= TOLERANCE
                && canFit(query, box, landing) && !query.missing ? landing : null;
    }

    private Attempt simulate(Query query, MobContext mob, Pos start, Point target, boolean jump) {
        Pos position = start;
        Pos takeoff = start;
        double verticalVelocity = jump ? jumpImpulse : 0;
        double fallOrigin = start.y();
        boolean onGround = true;
        for (int tick = 0; tick < maxTicks; tick++) {
            final double dx = target.x() - position.x();
            final double dz = target.z() - position.z();
            final double distance = Math.hypot(dx, dz);
            final double scale = distance > speed ? speed / distance : 1;
            final var physics = PhysicsUtils.simulateMovement(position,
                    new Vec(dx * scale, verticalVelocity, dz * scale), mob.boundingBox(),
                    query.instance.getWorldBorder(), query, aerodynamics,
                    false, true, onGround, false, mob.stepHeight(), null);
            if (query.missing) break;
            final Pos next = physics.newPosition();
            // Resolve supported walking horizontally, then probe down separately. Combining a
            // downward input with horizontal motion can catch the side of a neighboring floor
            // box at a block seam, unnecessarily invoking stepping under a low overhang.
            final boolean grounded = physics.isOnGround() || (!jump && onGround
                    && verticalVelocity == 0 && supported(query, mob.boundingBox(), next));
            if (query.missing) break;
            // Check before accepting a landing, including a fall ending in a single large sweep.
            if (fallOrigin - next.y() > mob.safeFallDistance() + TOLERANCE) break;
            if (grounded) {
                if (horizontalDistance(next, target) <= TOLERANCE
                        && canFit(query, mob.boundingBox(), next) && !query.missing) {
                    return new Attempt(next, takeoff);
                }
                // A jump is one airborne attempt. Do not silently jump again or walk after landing.
                if (jump) break;
                takeoff = next;
                fallOrigin = next.y();
            }
            // A grounded obstruction cannot be overcome by repeating the same walking input.
            if (!jump && onGround && grounded && next.samePoint(position)) break;
            position = next;
            onGround = grounded;
            verticalVelocity = grounded ? 0 : physics.newVelocity().y();
        }
        return new Attempt(null, takeoff);
    }

    private static NodeEvaluationResult result(Node requested, Pos landing) {
        if (landing.samePoint(requested.point())) return VALID;
        return new NodeEvaluationResult(NodeEvaluationResult.Status.VALID_MOVE,
                new Node(landing, requested.start(), requested.target(), requested.depth()));
    }

    private static double horizontalDistance(Point a, Point b) {
        return Math.hypot(a.x() - b.x(), a.z() - b.z());
    }

    private static boolean supported(Query query, BoundingBox box, Pos position) {
        return CollisionUtils.handlePhysics(query, box, position, SUPPORT_PROBE, null, false).isOnGround();
    }

    private static boolean canFit(Query query, BoundingBox box, Pos position) {
        if (!query.instance.getWorldBorder().inBounds(position, box)) return false;
        // Include the layer below the feet: fences/walls can extend beyond their owning block.
        final int minX = (int) Math.floor(position.x() + box.minX());
        final int maxX = (int) Math.floor(position.x() + box.maxX() - Vec.EPSILON);
        final int minY = (int) Math.floor(position.y() + box.minY()) - 1;
        final int maxY = (int) Math.floor(position.y() + box.maxY() - Vec.EPSILON);
        final int minZ = (int) Math.floor(position.z() + box.minZ());
        final int maxZ = (int) Math.floor(position.z() + box.maxZ() - Vec.EPSILON);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int y = minY; y <= maxY; y++) {
                    if (query.getBlock(x, y, z, Block.Getter.Condition.TYPE).collisionShape()
                            .intersectBox(position.sub(x, y, z), box)) return false;
                }
            }
        }
        return !query.missing;
    }

    private record Attempt(@Nullable Pos landing, Pos takeoff) {
    }

    /** Local caches avoid repeated instance lookups/locking during the bounded simulations. */
    private static final class Query implements Block.Getter {
        private final Instance instance;
        private final boolean autoLoad;
        private final Long2ObjectOpenHashMap<CachedChunk> chunks = new Long2ObjectOpenHashMap<>(4);
        private boolean missing;

        private Query(Instance instance, boolean autoLoad) {
            this.instance = instance;
            this.autoLoad = autoLoad;
        }

        @Override
        public Block getBlock(int x, int y, int z, Condition condition) {
            final int chunkX = x >> 4;
            final int chunkZ = z >> 4;
            final long chunkKey = ((long) chunkX << 32) | (chunkZ & 0xffffffffL);
            CachedChunk cached = chunks.get(chunkKey);
            if (cached == null) {
                Chunk chunk = instance.getChunk(chunkX, chunkZ);
                if ((chunk == null || !chunk.isLoaded()) && autoLoad) {
                    chunk = instance.loadChunk(chunkX, chunkZ).join();
                }
                if (chunk == null || !chunk.isLoaded()) {
                    missing = true;
                    return Block.STONE; // Fail closed; physics never receives null or unknown air.
                }
                cached = new CachedChunk(chunk);
                chunks.put(chunkKey, cached);
            }
            // Full signed Y plus local X/Z; no height truncation or coordinate aliasing.
            final long blockKey = ((long) y << 8) | ((x & 15) << 4) | (z & 15);
            Block block = cached.blocks.get(blockKey);
            if (block == null) {
                cached.chunk.lockReadLock();
                try {
                    if (!cached.chunk.isLoaded()) {
                        missing = true;
                        return Block.STONE;
                    }
                    block = cached.chunk.getBlock(x, y, z, Condition.TYPE);
                } finally {
                    cached.chunk.unlockReadLock();
                }
                if (block == null) {
                    missing = true;
                    return Block.STONE;
                }
                cached.blocks.put(blockKey, block);
            }
            return block;
        }
    }

    private static final class CachedChunk {
        private final Chunk chunk;
        private final Long2ObjectOpenHashMap<Block> blocks = new Long2ObjectOpenHashMap<>(64);

        private CachedChunk(Chunk chunk) {
            this.chunk = chunk;
        }
    }
}
