package ru.borisov.javafx.walker3d;

import java.util.ArrayList;
import java.util.List;
import javafx.scene.Group;

public class EnemyManager {

    private final List<EnemyUnit> enemies = new ArrayList<>();

    public void buildEnemies(Group world, WorldMap worldMap) {
        enemies.clear();
        List<double[]> spawns = worldMap.findEnemies();
        for (int i = 0; i < spawns.size(); i++) {
            double[] pos = spawns.get(i);
            EnemyUnit unit = new EnemyUnit(pos[0], pos[1], i * 1.4);
            enemies.add(unit);
            world.getChildren().add(unit.getGroup());
        }
    }

    public void reset() {
        for (EnemyUnit unit : enemies) {
            unit.reset();
        }
    }

    public boolean update(double dt, double timeSeconds, double playerX, double playerZ, WorldMap worldMap) {
        boolean hit = false;
        for (EnemyUnit unit : enemies) {
            unit.update(dt, timeSeconds, playerX, playerZ, worldMap);
            if (unit.hitsPlayer(playerX, playerZ)) {
                hit = true;
            }
        }
        return hit;
    }

    public List<EnemyUnit> getEnemies() {
        return enemies;
    }
}
