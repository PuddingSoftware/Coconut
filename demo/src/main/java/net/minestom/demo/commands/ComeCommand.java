package net.minestom.demo.commands;

import net.minestom.server.command.builder.Command;
import net.minestom.server.command.builder.condition.Conditions;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.LivingEntity;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.attribute.Attribute;
import net.minestom.server.instance.Instance;
import net.minestom.server.pathfinding.Pathfinder;
import net.minestom.server.pathfinding.context.MobContext;
import net.minestom.server.pathfinding.data.Path;
import net.minestom.server.pathfinding.evaluator.types.NewGroundNodeEvaluator;
import net.minestom.server.pathfinding.options.PathfinderOptions;
import net.minestom.server.pathfinding.utils.PathUtils;

import java.util.concurrent.atomic.AtomicBoolean;

public class ComeCommand extends Command {

    private final Pathfinder pathfinder;

    public ComeCommand() {
        super("come");

        this.pathfinder = new Pathfinder(new PathfinderOptions.Builder()
                .nodeEvaluator(new NewGroundNodeEvaluator())
                .build());

        setCondition(Conditions::playerOnly);

        setDefaultExecutor((sender, _) -> {
            final Player player = (Player) sender;
            final Instance currentInstance = player.getInstance();

            int foundAmount = 0;
            int bestEffortAmount = 0;
            long startTime = System.currentTimeMillis();
            for (Entity entity : currentInstance.getEntities()) {
                if (!(entity instanceof LivingEntity livingEntity))
                    continue;

                livingEntity.getAttribute(Attribute.MOVEMENT_SPEED).setBaseValue(0.2);

                final Path path = Pathfinder.DEFAULT_PATHFINDER.findPath(
                        livingEntity.getPosition(),
                        player.getPosition(),
                        new MobContext(
                                currentInstance,
                                livingEntity.getBoundingBox(),
                                livingEntity.getPosition(),
                                livingEntity.getAttributeValue(Attribute.STEP_HEIGHT),
                                livingEntity.getAttributeValue(Attribute.SAFE_FALL_DISTANCE)
                        ),
                        1,
                        new AtomicBoolean(false)
                ).join();

                if (path.state() == Path.State.FAILED) {
                    System.out.println("Could not compute path.");
                    continue;
                }

                System.out.println("Path Size: " + path.points().size());

                if (path.state() == Path.State.FOUND) {
                    foundAmount++;
                }

                if (path.state() == Path.State.BEST_EFFORT) {
                    bestEffortAmount++;
                }

                PathUtils.drawPath(livingEntity.getUuid(), path);
            }
            long endTime = System.currentTimeMillis();

            System.out.println("Took " + (endTime - startTime) + "ms to find " + foundAmount + " paths and partly find " + bestEffortAmount + " paths.");
        });
    }
}