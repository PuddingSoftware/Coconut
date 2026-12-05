package net.minestom.server.entity.pathfinding;

import net.minestom.server.collision.Aerodynamics;
import net.minestom.server.collision.BoundingBox;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.WorldBorder;
import net.minestom.server.instance.block.Block;
import net.minestom.server.pathfinding.context.MobContext;
import net.minestom.server.pathfinding.data.Node;
import net.minestom.server.pathfinding.evaluator.result.NodeEvaluationResult;
import net.minestom.server.pathfinding.evaluator.types.NewGroundNodeEvaluator;
import net.minestom.server.pathfinding.options.PathfinderOptions;
import net.minestom.testing.Env;
import net.minestom.testing.EnvTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@EnvTest
class NewGroundNodeEvaluatorIntegrationTest {
    private static final Pos START = new Pos(8.5, 40, 8.5);
    private static final BoundingBox BOX = new BoundingBox(0.6, 1.8, 0.6);
    private static final Aerodynamics AIR = new Aerodynamics(0.08, 0.98, 0.98);
    private static final NewGroundNodeEvaluator WALK = new NewGroundNodeEvaluator(0.2, 0, AIR, 80);
    private static final NewGroundNodeEvaluator JUMP = new NewGroundNodeEvaluator();

    @ParameterizedTest
    @CsvSource({"east,1,0", "west,-1,0", "south,0,1", "north,0,-1"})
    void climbBothStairRisers(String facing, int x, int z, Env env) {
        var instance = env.createFlatInstance();
        instance.setBlock(8 + x, 40, 8 + z, Block.STONE_STAIRS.withProperties(Map.of(
                "facing", facing, "half", "bottom", "shape", "straight")));
        assertLanding(evaluate(WALK, instance, START, START.add(x, 0, z), BOX, 0.6, 3), 41);
    }

    @ParameterizedTest
    @ValueSource(strings = {"straight", "inner_left", "inner_right", "outer_left", "outer_right"})
    void rotatedAndCornerStairsRemainCollisionSafe(String shape, Env env) {
        var instance = env.createFlatInstance();
        instance.setBlock(9, 40, 8, Block.STONE_STAIRS.withProperties(Map.of(
                "facing", "east", "half", "bottom", "shape", shape)));
        // At the center line this box overlaps the full-height wing of an inner corner.
        if (shape.startsWith("inner")) {
            assertInvalid(evaluate(WALK, instance, START, START.add(1, 0, 0), BOX, 0.6, 3));
        } else {
            assertLanding(evaluate(WALK, instance, START, START.add(1, 0, 0), BOX, 0.6, 3), 41);
        }
        assertLanding(evaluate(JUMP, instance, START, START.add(1, 0, 0), BOX, 0.6, 3), 41);
    }

    @ParameterizedTest
    @ValueSource(strings = {"inner_left", "inner_right"})
    void innerCornerDependsOnPositionAndWidth(String shape, Env env) {
        var instance = env.createFlatInstance();
        instance.setBlock(9, 40, 8, Block.STONE_STAIRS.withProperties(Map.of(
                "facing", "east", "half", "bottom", "shape", shape)));
        var narrow = new BoundingBox(0.2, 1.8, 0.2);
        var north = START.withZ(8.2);
        var south = START.withZ(8.8);
        var northMove = evaluate(WALK, instance, north, north.add(1, 0, 0), narrow, 0.6, 3);
        var southMove = evaluate(WALK, instance, south, south.add(1, 0, 0), narrow, 0.6, 3);
        // Exactly one approach has a half-height tread before the top, depending on rotation.
        assertNotEquals(northMove.status(), southMove.status());
        assertLanding(northMove.status() == NodeEvaluationResult.Status.VALID_MOVE ? northMove : southMove, 41);
    }

    @ParameterizedTest
    @CsvSource({"0.49,false", "0.5,true", "0.6,true"})
    void exactStepLimit(double step, boolean valid, Env env) {
        var instance = env.createFlatInstance();
        instance.setBlock(9, 40, 8, Block.STONE_SLAB);
        var result = evaluate(WALK, instance, START, START.add(1, 0, 0), BOX, step, 3);
        if (valid) assertLanding(result, 40.5);
        else assertInvalid(result);
    }

    @Test
    void diagonalCornerCannotBeCut(Env env) {
        var instance = env.createFlatInstance();
        for (int y = 40; y < 44; y++) {
            instance.setBlock(9, y, 8, Block.STONE);
            instance.setBlock(8, y, 9, Block.STONE);
        }
        assertInvalid(evaluate(JUMP, instance, START, START.add(1, 0, 1), BOX, 0.6, 3));
    }

    @Test
    void tallMobCannotEnterLowPassage(Env env) {
        var instance = env.createFlatInstance();
        instance.setBlock(9, 42, 8, Block.STONE);
        assertLanding(evaluate(WALK, instance, START, START.add(1, 0, 0), BOX, 0.6, 3), 40);
        assertInvalid(evaluate(JUMP, instance, START, START.add(1, 0, 0), new BoundingBox(0.6, 2.8, 0.6), 0.6, 3));
    }

    @Test
    void stairBackRequiresJump(Env env) {
        var instance = env.createFlatInstance();
        instance.setBlock(9, 40, 8, Block.STONE_STAIRS.withProperty("facing", "west"));
        assertInvalid(evaluate(WALK, instance, START, START.add(1, 0, 0), BOX, 0.6, 3));
        assertLanding(evaluate(JUMP, instance, START, START.add(1, 0, 0), BOX, 0.6, 3), 41);
    }

    @Test
    void slabWithLimitedHeadroom(Env env) {
        var instance = env.createFlatInstance();
        instance.setBlock(9, 40, 8, Block.STONE_SLAB);
        instance.setBlock(8, 42, 8, Block.STONE);
        var shortBox = new BoundingBox(0.6, 1.45, 0.6);
        assertLanding(evaluate(WALK, instance, START, START.add(1, 0, 0), shortBox, 0.6, 3), 40.5);
        assertInvalid(evaluate(JUMP, instance, START, START.add(1, 0, 0), BOX, 0.6, 3));
    }

    @Test
    void fullBlockAndUnreachableWall(Env env) {
        var instance = env.createFlatInstance();
        instance.setBlock(9, 40, 8, Block.STONE);
        assertInvalid(evaluate(WALK, instance, START, START.add(1, 0, 0), BOX, 0.6, 3));
        assertLanding(evaluate(JUMP, instance, START, START.add(1, 0, 0), BOX, 0.6, 3), 41);
        instance.setBlock(9, 41, 8, Block.STONE);
        assertInvalid(evaluate(JUMP, instance, START, START.add(1, 0, 0), BOX, 0.6, 3));
    }

    @Test
    void gapRequiresAnActualJump(Env env) {
        var instance = env.createFlatInstance();
        for (int y = 36; y < 40; y++) instance.setBlock(9, y, 8, Block.AIR);
        var target = START.add(2, 0, 0);
        assertInvalid(evaluate(WALK, instance, START, target, BOX, 0.6, 3));
        assertLanding(evaluate(JUMP, instance, START, target, BOX, 0.6, 3), 40);
    }

    @Test
    void wideBoxChecksAdjacentColumns(Env env) {
        var instance = env.createFlatInstance();
        instance.setBlock(9, 40, 9, Block.STONE);
        instance.setBlock(9, 41, 9, Block.STONE);
        var target = START.add(1, 0, 0);
        assertLanding(evaluate(WALK, instance, START, target, BOX, 0.6, 3), 40);
        assertInvalid(evaluate(JUMP, instance, START, target, new BoundingBox(1.4, 1.8, 1.4), 0.6, 3));
    }

    @Test
    void offsetBoxAndSupportAwayFromCenter(Env env) {
        var instance = env.createEmptyInstance();
        instance.setBlock(8, 39, 9, Block.STONE);
        instance.setBlock(9, 39, 9, Block.STONE);
        var offset = new BoundingBox(new Vec(-0.2, 0, 0.6), new Vec(0.2, 1.8, 1.4));
        assertLanding(evaluate(WALK, instance, START, START.add(1, 0, 0), offset, 0.6, 3), 40);
    }

    @Test
    void safeFallsForLargeBoxes(Env env) {
        var instance = env.createFlatInstance();
        instance.setBlock(8, 40, 8, Block.STONE);
        var start = START.add(0, 1, 0);
        var box = new BoundingBox(1.4, 1.8, 1.4);
        var target = start.add(2, 0, 0);
        assertLanding(evaluate(WALK, instance, start, target, box, 0.6, 1), 40);
        assertInvalid(evaluate(JUMP, instance, start, target, box, 0.6, 0.5));
    }

    @Test
    void startMustFitAndHaveSupport(Env env) {
        var instance = env.createFlatInstance();
        instance.loadChunk(0, 0).join();
        assertNotNull(WALK.getValidStart(new MobContext(instance, BOX, START, 0.6, 3), START));
        assertNull(WALK.getValidStart(new MobContext(instance, BOX, START.add(0, 2, 0), 0.6, 3), START));
        instance.setBlock(8, 40, 8, Block.STONE);
        assertNull(WALK.getValidStart(new MobContext(instance, BOX, START, 0.6, 3), START));
    }

    @Test
    void unloadedChunkUnderAnyPartOfBoxIsRejected(Env env) {
        var instance = env.createFlatInstance();
        instance.loadChunk(0, 0).join();
        var start = new Pos(15.5, 40, 8.5);
        assertInvalid(evaluate(WALK, instance, start, start.add(1, 0, 0), BOX, 0.6, 3));
        assertNull(instance.getChunk(1, 0));
        var options = new PathfinderOptions.Builder().nodeEvaluator(WALK).autoLoadChunks(true).build();
        var target = start.add(1, 0, 0);
        var result = WALK.isValidMove(node(start, 0), node(target, 1),
                new MobContext(instance, BOX, start, 0.6, 3), options);
        assertLanding(result, 40);
        assertNotNull(instance.getChunk(1, 0));
    }

    @Test
    void worldBorderAndWorldEditsAreRespected(Env env) {
        var instance = env.createFlatInstance();
        instance.loadChunk(0, 0).join();
        var target = START.add(1, 0, 0);
        assertLanding(evaluate(WALK, instance, START, target, BOX, 0.6, 3), 40);
        instance.setBlock(9, 40, 8, Block.STONE);
        assertInvalid(evaluate(WALK, instance, START, target, BOX, 0.6, 3));
        instance.setBlock(9, 40, 8, Block.AIR);
        instance.setWorldBorder(new WorldBorder(2, 8, 8, 0, 0));
        assertInvalid(evaluate(JUMP, instance, START, target, BOX, 0.6, 3));
    }

    private static NodeEvaluationResult evaluate(NewGroundNodeEvaluator evaluator, Instance instance,
                                                 Pos start, Pos target, BoundingBox box, double step, double fall) {
        // Fixtures may have no blocks above the generated floor, so load the source explicitly.
        instance.loadChunk(start.chunkX(), start.chunkZ()).join();
        return evaluator.isValidMove(node(start, 0), node(target, 1),
                new MobContext(instance, box, start, step, fall),
                new PathfinderOptions.Builder().nodeEvaluator(evaluator).build());
    }

    private static Node node(Pos position, int depth) {
        return new Node(position, START, START.add(1, 0, 0), depth);
    }

    private static void assertInvalid(NodeEvaluationResult result) {
        assertEquals(NodeEvaluationResult.Status.INVALID_MOVE, result.status());
    }

    private static void assertLanding(NodeEvaluationResult result, double y) {
        assertEquals(NodeEvaluationResult.Status.VALID_MOVE, result.status());
        if (result.newNode() != null) {
            assertEquals(y, result.newNode().point().y(), 1e-5);
            assertEquals(1, result.newNode().depth());
        } else {
            assertEquals(40, y); // The requested Y in these fixtures.
        }
    }
}
