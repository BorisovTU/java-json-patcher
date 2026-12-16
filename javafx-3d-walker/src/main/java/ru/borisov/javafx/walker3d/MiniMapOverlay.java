package ru.borisov.javafx.walker3d;

import java.util.List;
import javafx.event.Event;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.ArcType;

public class MiniMapOverlay extends StackPane {

    private static final double MINI_CANVAS_SIZE = 196.0;

    private final Canvas canvas = new Canvas(MINI_CANVAS_SIZE, MINI_CANVAS_SIZE);

    private final Label titleLabel = new Label("Карта [M]");

    private final Label actionBadge = new Label("⛶");

    private final Label legendLabel = new Label("● Вы   |   ◆ Кристалл   |   ▲ Страж   |   ◎ Портал   |   Клик или [M] — свернуть");

    private final VBox contentBox;

    private boolean expanded = false;

    public MiniMapOverlay(Runnable onToggle) {
        titleLabel.setStyle("-fx-text-fill: #d8ecff; -fx-font-size: 12px; -fx-font-weight: bold;");
        actionBadge.setStyle("-fx-text-fill: #7ce2ff; -fx-font-size: 13px; -fx-font-weight: bold;");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox header = new HBox(6, titleLabel, spacer, actionBadge);
        header.setAlignment(Pos.CENTER_LEFT);
        legendLabel.setStyle("-fx-text-fill: #b9d2ee; -fx-font-size: 13px; -fx-font-weight: bold;");
        legendLabel.setVisible(false);
        legendLabel.setManaged(false);
        StackPane canvasHolder = new StackPane(canvas);
        VBox.setVgrow(canvasHolder, Priority.ALWAYS);
        contentBox = new VBox(6, header, canvasHolder, legendLabel);
        contentBox.setAlignment(Pos.CENTER);
        contentBox.setPadding(new Insets(8));
        getChildren().add(contentBox);
        setCursor(Cursor.HAND);
        setPickOnBounds(true);
        setOnMousePressed(Event::consume);
        setOnMouseDragged(Event::consume);
        setOnMouseClicked(event -> {
            onToggle.run();
            event.consume();
        });
        applyStyle();
    }

    public boolean isExpanded() {
        return expanded;
    }

    public void toggleExpanded(StackPane parentRoot) {
        expanded = !expanded;
        applyStyle();
        updateLayout(parentRoot);
    }

    private void applyStyle() {
        if (expanded) {
            setStyle("-fx-background-color: rgba(8, 13, 24, 0.78);" + "-fx-background-radius: 14;" + "-fx-border-color: rgba(80, 215, 255, 0.72);" + "-fx-border-width: 2;" + "-fx-border-radius: 14;");
            titleLabel.setText("Карта лабиринта (полный экран)");
            titleLabel.setStyle("-fx-text-fill: #e8f4ff; -fx-font-size: 16px; -fx-font-weight: bold;");
            actionBadge.setText("✕");
            actionBadge.setStyle("-fx-text-fill: #7ce2ff; -fx-font-size: 16px; -fx-font-weight: bold;");
            legendLabel.setVisible(true);
            legendLabel.setManaged(true);
        } else {
            setStyle("-fx-background-color: rgba(10, 16, 28, 0.56);" + "-fx-background-radius: 10;" + "-fx-border-color: rgba(80, 210, 255, 0.52);" + "-fx-border-width: 1.5;" + "-fx-border-radius: 10;");
            titleLabel.setText("Карта [M]");
            titleLabel.setStyle("-fx-text-fill: #d8ecff; -fx-font-size: 12px; -fx-font-weight: bold;");
            actionBadge.setText("⛶");
            actionBadge.setStyle("-fx-text-fill: #7ce2ff; -fx-font-size: 13px; -fx-font-weight: bold;");
            legendLabel.setVisible(false);
            legendLabel.setManaged(false);
        }
    }

    public void updateLayout(StackPane parentRoot) {
        if (expanded) {
            double rootW = Math.max(parentRoot.getWidth(), 600.0);
            double rootH = Math.max(parentRoot.getHeight(), 480.0);
            StackPane.setAlignment(this, Pos.CENTER);
            StackPane.setMargin(this, new Insets(18));
            setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
            setPrefSize(rootW - 36.0, rootH - 36.0);
            double size = Math.max(240.0, Math.min(rootW - 84.0, rootH - 120.0));
            canvas.setWidth(size);
            canvas.setHeight(size);
        } else {
            StackPane.setAlignment(this, Pos.TOP_RIGHT);
            StackPane.setMargin(this, new Insets(14));
            setPrefSize(214.0, 238.0);
            setMaxSize(214.0, 238.0);
            canvas.setWidth(MINI_CANVAS_SIZE);
            canvas.setHeight(MINI_CANVAS_SIZE);
        }
    }

    public void render(WorldMap worldMap, double playerX, double playerZ, double yaw, List<double[]> crystalPositions, boolean[] crystalCollected, double[] exitPos, boolean portalActive, List<EnemyUnit> enemies, double timeSeconds) {
        double w = canvas.getWidth();
        double h = canvas.getHeight();
        GraphicsContext gc = canvas.getGraphicsContext2D();
        gc.clearRect(0, 0, w, h);
        int rows = worldMap.getRows();
        int cols = worldMap.getCols();
        double mapSize = Math.min(w, h) - 8.0;
        double cellSize = mapSize / Math.max(rows, cols);
        double offsetX = (w - cols * cellSize) / 2.0;
        double offsetY = (h - rows * cellSize) / 2.0;
        double totalH = rows * cellSize;
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                double x = offsetX + c * cellSize;
                double y = offsetY + totalH - (r + 1) * cellSize;
                char cell = worldMap.getCell(r, c);
                if (cell == '#') {
                    gc.setFill(Color.rgb(92, 110, 138, 0.85));
                    gc.fillRect(x, y, cellSize, cellSize);
                    gc.setStroke(Color.rgb(35, 45, 62, 0.75));
                    gc.setLineWidth(1.0);
                    gc.strokeRect(x, y, cellSize, cellSize);
                } else {
                    gc.setFill(Color.rgb(22, 32, 50, 0.45));
                    gc.fillRect(x, y, cellSize, cellSize);
                    if (cell == 'P') {
                        gc.setFill(Color.rgb(175, 175, 168, 0.9));
                        double pr = cellSize * 0.52;
                        gc.fillOval(x + (cellSize - pr) / 2.0, y + (cellSize - pr) / 2.0, pr, pr);
                    }
                }
            }
        }
        double exitMapX = offsetX + (exitPos[0] / WorldMap.TILE_SIZE) * cellSize;
        double exitMapY = offsetY + totalH - (exitPos[1] / WorldMap.TILE_SIZE) * cellSize;
        double portalRadius = cellSize * (0.34 + 0.05 * Math.sin(timeSeconds * 4.0));
        gc.setFill(portalActive ? Color.rgb(55, 255, 160, 0.92) : Color.rgb(225, 65, 75, 0.85));
        gc.fillOval(exitMapX - portalRadius, exitMapY - portalRadius, portalRadius * 2.0, portalRadius * 2.0);
        gc.setStroke(Color.WHITE);
        gc.setLineWidth(1.4);
        gc.strokeOval(exitMapX - portalRadius, exitMapY - portalRadius, portalRadius * 2.0, portalRadius * 2.0);
        for (int i = 0; i < crystalPositions.size(); i++) {
            if (!crystalCollected[i]) {
                double[] pos = crystalPositions.get(i);
                double cx = offsetX + (pos[0] / WorldMap.TILE_SIZE) * cellSize;
                double cy = offsetY + totalH - (pos[1] / WorldMap.TILE_SIZE) * cellSize;
                double r = cellSize * 0.25;
                gc.setFill(Color.rgb(55, 235, 255, 0.95));
                gc.fillPolygon(new double[] { cx, cx + r, cx, cx - r }, new double[] { cy - r, cy, cy + r, cy }, 4);
            }
        }
        for (EnemyUnit enemy : enemies) {
            double ex = offsetX + (enemy.getX() / WorldMap.TILE_SIZE) * cellSize;
            double ey = offsetY + totalH - (enemy.getZ() / WorldMap.TILE_SIZE) * cellSize;
            double er = cellSize * 0.30;
            double rad = Math.toRadians(enemy.getYaw());
            double dx = Math.sin(rad);
            double dy = -Math.cos(rad);
            double px = -dy;
            double py = dx;
            gc.setFill(Color.rgb(255, 75, 75, 0.96));
            gc.fillPolygon(new double[] { ex + dx * er, ex - dx * er * 0.75 + px * er * 0.72, ex - dx * er * 0.75 - px * er * 0.72 }, new double[] { ey + dy * er, ey - dy * er * 0.75 + py * er * 0.72, ey - dy * er * 0.75 - py * er * 0.72 }, 3);
        }
        double playerMapX = offsetX + (playerX / WorldMap.TILE_SIZE) * cellSize;
        double playerMapY = offsetY + totalH - (playerZ / WorldMap.TILE_SIZE) * cellSize;
        double yawRad = Math.toRadians(yaw);
        double fx = Math.sin(yawRad);
        double fy = -Math.cos(yawRad);
        double rx = -fy;
        double ry = fx;
        double fovR = cellSize * 1.45;
        double centerAngle = -Math.toDegrees(Math.atan2(fy, fx));
        gc.setFill(Color.rgb(120, 255, 160, 0.24));
        gc.fillArc(playerMapX - fovR, playerMapY - fovR, fovR * 2.0, fovR * 2.0, centerAngle - 30.0, 60.0, ArcType.ROUND);
        double pr = cellSize * 0.34;
        gc.setFill(Color.rgb(110, 255, 125, 0.98));
        gc.fillPolygon(new double[] { playerMapX + fx * pr, playerMapX - fx * pr * 0.7 + rx * pr * 0.72, playerMapX - fx * pr * 0.7 - rx * pr * 0.72 }, new double[] { playerMapY + fy * pr, playerMapY - fy * pr * 0.7 + ry * pr * 0.72, playerMapY - fy * pr * 0.7 - ry * pr * 0.72 }, 3);
    }
}
