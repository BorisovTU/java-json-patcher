package ru.borisov.javafx.walker3d;

import java.util.ArrayList;
import java.util.List;

public class WorldMap {

    public static final double TILE_SIZE = 100.0;

    public static final double WALL_HEIGHT = 120.0;

    public static final double PILLAR_RADIUS = 24.0;

    private static final String[] GRID = { "#############", "#S..#...C...#", "#.#.#.###.#.#", "#.#..M#...#.#", "#.###.#.#P#.#", "#...C...#...#", "###.#.###.###", "#M..#...C...#", "#.P.###.###.#", "#.#...#..M#.#", "#.#.#.#.#.#.#", "#C..#...C..E#", "#############" };

    public int getRows() {
        return GRID.length;
    }

    public int getCols() {
        return GRID[0].length();
    }

    public char getCell(int row, int col) {
        if (row < 0 || row >= getRows() || col < 0 || col >= getCols()) {
            return '#';
        }
        return GRID[row].charAt(col);
    }

    public double tileCenterX(int col) {
        return (col + 0.5) * TILE_SIZE;
    }

    public double tileCenterZ(int row) {
        return (row + 0.5) * TILE_SIZE;
    }

    public double[] findStartPosition() {
        for (int r = 0; r < getRows(); r++) {
            for (int c = 0; c < getCols(); c++) {
                if (getCell(r, c) == 'S') {
                    return new double[] { tileCenterX(c), tileCenterZ(r) };
                }
            }
        }
        return new double[] { tileCenterX(1), tileCenterZ(1) };
    }

    public double[] findExitPosition() {
        for (int r = 0; r < getRows(); r++) {
            for (int c = 0; c < getCols(); c++) {
                if (getCell(r, c) == 'E') {
                    return new double[] { tileCenterX(c), tileCenterZ(r) };
                }
            }
        }
        return new double[] { tileCenterX(getCols() - 2), tileCenterZ(getRows() - 2) };
    }

    public List<double[]> findCrystals() {
        List<double[]> list = new ArrayList<>();
        for (int r = 0; r < getRows(); r++) {
            for (int c = 0; c < getCols(); c++) {
                if (getCell(r, c) == 'C') {
                    list.add(new double[] { tileCenterX(c), tileCenterZ(r) });
                }
            }
        }
        return list;
    }

    public boolean collides(double x, double z, double playerRadius) {
        int minCol = (int) Math.floor((x - playerRadius) / TILE_SIZE) - 1;
        int maxCol = (int) Math.floor((x + playerRadius) / TILE_SIZE) + 1;
        int minRow = (int) Math.floor((z - playerRadius) / TILE_SIZE) - 1;
        int maxRow = (int) Math.floor((z + playerRadius) / TILE_SIZE) + 1;
        for (int r = minRow; r <= maxRow; r++) {
            for (int c = minCol; c <= maxCol; c++) {
                char cell = getCell(r, c);
                if (cell == '#') {
                    double minX = c * TILE_SIZE;
                    double maxX = (c + 1) * TILE_SIZE;
                    double minZ = r * TILE_SIZE;
                    double maxZ = (r + 1) * TILE_SIZE;
                    double closestX = Math.max(minX, Math.min(x, maxX));
                    double closestZ = Math.max(minZ, Math.min(z, maxZ));
                    double dx = x - closestX;
                    double dz = z - closestZ;
                    if (dx * dx + dz * dz < playerRadius * playerRadius) {
                        return true;
                    }
                } else if (cell == 'P') {
                    double dx = x - tileCenterX(c);
                    double dz = z - tileCenterZ(r);
                    double minDist = playerRadius + PILLAR_RADIUS;
                    if (dx * dx + dz * dz < minDist * minDist) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
    
    public List<double[]> findEnemies() {
        List<double[]> list = new ArrayList<>();
        for (int r = 0; r < getRows(); r++) {
            for (int c = 0; c < getCols(); c++) {
                if (getCell(r, c) == 'M') {
                    list.add(new double[] { tileCenterX(c), tileCenterZ(r) });
                }
            }
        }
        return list;
    }
}
