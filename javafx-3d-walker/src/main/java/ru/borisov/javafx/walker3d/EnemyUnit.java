package ru.borisov.javafx.walker3d;

import java.util.ArrayList;
import java.util.List;
import javafx.scene.Group;
import javafx.scene.paint.PhongMaterial;
import javafx.scene.shape.Box;
import javafx.scene.shape.Cylinder;
import javafx.scene.shape.Sphere;
import javafx.scene.transform.Rotate;
import javafx.scene.transform.Translate;

public class EnemyUnit {

    private static final double RADIUS = 17.0;

    private static final double PATROL_SPEED = 88.0;

    private static final double CHASE_SPEED = 132.0;

    private static final double CHASE_RANGE = 380.0;

    private static final int[][] CARDINALS = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };

    private final Group group = new Group();

    private final Translate translate = new Translate();

    private final Rotate rotateY = new Rotate(0, Rotate.Y_AXIS);

    private final Box halo;

    private final double spawnX;

    private final double spawnZ;

    private final double phase;

    private double x;

    private double z;

    private int dirX = 1;

    private int dirZ = 0;

    private double yaw = 90.0;

    private int lastDecisionRow = -1;

    private int lastDecisionCol = -1;

    public EnemyUnit(double startX, double startZ, double phase) {
        this.spawnX = startX;
        this.spawnZ = startZ;
        this.phase = phase;
        PhongMaterial bodyMat = TextureFactory.createEnemyBodyMaterial();
        PhongMaterial eyeMat = TextureFactory.createEnemyEyeMaterial();
        Cylinder body = new Cylinder(15.0, 46.0);
        body.setMaterial(bodyMat);
        body.setTranslateY(-23.0);
        Box shoulders = new Box(36.0, 10.0, 14.0);
        shoulders.setMaterial(bodyMat);
        shoulders.setTranslateY(-41.0);
        Sphere head = new Sphere(11.5);
        head.setMaterial(bodyMat);
        head.setTranslateY(-55.0);
        Box visor = new Box(16.0, 5.5, 9.0);
        visor.setMaterial(eyeMat);
        visor.setTranslateY(-56.0);
        visor.setTranslateZ(8.0);
        halo = new Box(12.0, 12.0, 12.0);
        halo.setMaterial(eyeMat);
        halo.setTranslateY(-76.0);
        group.getChildren().addAll(body, shoulders, head, visor, halo);
        group.getTransforms().addAll(translate, rotateY);
        reset();
    }

    public Group getGroup() {
        return group;
    }

    public double getX() {
        return x;
    }

    public double getZ() {
        return z;
    }

    public double getYaw() {
        return yaw;
    }

    public void reset() {
        x = spawnX;
        z = spawnZ;
        dirX = 1;
        dirZ = 0;
        yaw = 90.0;
        lastDecisionRow = -1;
        lastDecisionCol = -1;
        syncTransform(0.0);
    }

    public void update(double dt, double timeSeconds, double playerX, double playerZ, WorldMap worldMap) {
        double distToPlayer = Math.hypot(playerX - x, playerZ - z);
        boolean chasing = distToPlayer < CHASE_RANGE;
        double speed = chasing ? CHASE_SPEED : PATROL_SPEED;
        int col = (int) Math.floor(x / WorldMap.TILE_SIZE);
        int row = (int) Math.floor(z / WorldMap.TILE_SIZE);
        double cx = worldMap.tileCenterX(col);
        double cz = worldMap.tileCenterZ(row);
        boolean atCenter = Math.abs(x - cx) < 6.0 && Math.abs(z - cz) < 6.0;
        if (atCenter && (row != lastDecisionRow || col != lastDecisionCol)) {
            x = cx;
            z = cz;
            chooseDirection(row, col, cx, cz, playerX, playerZ, chasing, worldMap);
            lastDecisionRow = row;
            lastDecisionCol = col;
        }
        double nextX = x + dirX * speed * dt;
        double nextZ = z + dirZ * speed * dt;
        if (worldMap.collides(nextX, nextZ, RADIUS)) {
            lastDecisionRow = -1;
            lastDecisionCol = -1;
            chooseDirection(row, col, cx, cz, playerX, playerZ, chasing, worldMap);
            nextX = x + dirX * speed * dt;
            nextZ = z + dirZ * speed * dt;
            if (!worldMap.collides(nextX, nextZ, RADIUS)) {
                x = nextX;
                z = nextZ;
            }
        } else {
            x = nextX;
            z = nextZ;
        }
        double targetYaw = Math.toDegrees(Math.atan2(dirX, dirZ));
        double diff = ((targetYaw - yaw + 540.0) % 360.0) - 180.0;
        yaw += diff * Math.min(1.0, dt * 10.0);
        syncTransform(timeSeconds);
    }

    private void chooseDirection(int row, int col, double cx, double cz, double playerX, double playerZ, boolean chasing, WorldMap worldMap) {
        List<int[]> valid = new ArrayList<>();
        List<int[]> nonReverse = new ArrayList<>();
        for (int[] d : CARDINALS) {
            char cell = worldMap.getCell(row + d[1], col + d[0]);
            if (cell != '#' && cell != 'P') {
                valid.add(d);
                if (!(d[0] == -dirX && d[1] == -dirZ)) {
                    nonReverse.add(d);
                }
            }
        }
        List<int[]> candidates = nonReverse.isEmpty() ? valid : nonReverse;
        if (candidates.isEmpty()) {
            return;
        }
        int[] chosen;
        if (chasing) {
            chosen = candidates.get(0);
            double bestDist = Double.MAX_VALUE;
            for (int[] d : candidates) {
                double nx = cx + d[0] * WorldMap.TILE_SIZE;
                double nz = cz + d[1] * WorldMap.TILE_SIZE;
                double dist = Math.hypot(playerX - nx, playerZ - nz);
                if (dist < bestDist) {
                    bestDist = dist;
                    chosen = d;
                }
            }
        } else {
            chosen = candidates.get((int) (Math.random() * candidates.size()));
        }
        dirX = chosen[0];
        dirZ = chosen[1];
    }

    public boolean hitsPlayer(double playerX, double playerZ) {
        return Math.hypot(playerX - x, playerZ - z) < 34.0;
    }

    private void syncTransform(double timeSeconds) {
        translate.setX(x);
        translate.setY(0.0);
        translate.setZ(z);
        rotateY.setAngle(yaw);
        halo.setTranslateY(-76.0 + Math.sin(timeSeconds * 4.5 + phase) * 3.5);
        halo.setRotate(timeSeconds * 110.0);
    }
}
