package ru.borisov.javafx.walker3d;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javafx.animation.AnimationTimer;
import javafx.application.Application;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.AmbientLight;
import javafx.scene.Group;
import javafx.scene.PerspectiveCamera;
import javafx.scene.PointLight;
import javafx.scene.Scene;
import javafx.scene.SceneAntialiasing;
import javafx.scene.SubScene;
import javafx.scene.control.Label;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.paint.PhongMaterial;
import javafx.scene.shape.Box;
import javafx.scene.shape.Cylinder;
import javafx.scene.shape.Sphere;
import javafx.scene.transform.Rotate;
import javafx.scene.transform.Translate;
import javafx.stage.Stage;

public class WalkerGameApp extends Application {

    private static final double EYE_HEIGHT = 56.0;

    private static final double PLAYER_RADIUS = 18.0;

    private static final double MOVE_SPEED = 220.0;

    private static final double TURN_SPEED = 115.0;

    private static final double GRAVITY = 900.0;

    private static final double JUMP_VELOCITY = 290.0;

    private static final class CrystalItem {

        final Group group;

        final Sphere orb;

        final double x;

        final double z;

        boolean collected;

        CrystalItem(Group group, Sphere orb, double x, double z) {
            this.group = group;
            this.orb = orb;
            this.x = x;
            this.z = z;
        }
    }

    private final WorldMap worldMap = new WorldMap();

    private final Set<KeyCode> pressedKeys = new HashSet<>();

    private final List<CrystalItem> crystals = new ArrayList<>();

    private final PerspectiveCamera camera = new PerspectiveCamera(true);

    private final Translate camTranslate = new Translate();

    private final Rotate camYaw = new Rotate(0, Rotate.Y_AXIS);

    private final Rotate camPitch = new Rotate(0, Rotate.X_AXIS);

    private Group playerAvatar;

    private final Translate avatarTranslate = new Translate();

    private final Rotate avatarYaw = new Rotate(0, Rotate.Y_AXIS);

    private PointLight playerLight;

    private PointLight portalLight;

    private Sphere portalCore;

    private Label statusLabel;

    private Label hintLabel;

    private Label centerBanner;

    private double playerX;

    private double playerZ;

    private double playerYOffset;

    private double verticalVelocity;

    private double yaw;

    private double pitch;

    private double walkBobPhase;

    private double elapsedSeconds;

    private boolean flashlightOn = true;

    private boolean thirdPerson = false;

    private boolean portalActive = false;

    private boolean gameWon = false;

    private int collectedCount = 0;

    private double lastMouseX;

    private double lastMouseY;

private final EnemyManager enemyManager = new EnemyManager();

private MiniMapOverlay miniMap;

private StackPane rootPane;

private int playerHp = 3;

private double invulnTimer = 0.0;

private boolean gameLost = false;

    @Override
    public void start(Stage stage) {
        Group worldRoot = buildWorld();
        camera.setNearClip(0.1);
        camera.setFarClip(4000.0);
        camera.setFieldOfView(62.0);
        camera.getTransforms().addAll(camTranslate, camYaw, camPitch);
        SubScene subScene = new SubScene(worldRoot, 1100, 720, true, SceneAntialiasing.BALANCED);
        subScene.setFill(Color.rgb(12, 16, 26));
        subScene.setCamera(camera);
        StackPane root = new StackPane();
        rootPane = root;
        root.getChildren().add(subScene);
        subScene.widthProperty().bind(root.widthProperty());
        subScene.heightProperty().bind(root.heightProperty());

        VBox hud = buildHud();
        miniMap = new MiniMapOverlay(() -> {
            toggleMapExpanded();
            root.requestFocus();
        });
        root.getChildren().addAll(hud, miniMap);
        root.widthProperty().addListener((obs, oldVal, newVal) -> miniMap.updateLayout(root));
        root.heightProperty().addListener((obs, oldVal, newVal) -> miniMap.updateLayout(root));
        miniMap.updateLayout(root);
        resetGame();
        Scene scene = new Scene(root, 1100, 720);
        setupInput(scene, root);
        AnimationTimer timer = new AnimationTimer() {

            private long lastNanos = 0;

            @Override
            public void handle(long now) {
                if (lastNanos == 0) {
                    lastNanos = now;
                    return;
                }
                double dt = Math.min((now - lastNanos) / 1_000_000_000.0, 0.05);
                lastNanos = now;
                update(dt, now / 1_000_000_000.0);
            }
        };
        timer.start();
        stage.setTitle("JavaFX 3D Ходилка — Лабиринт Кристаллов");
        stage.setScene(scene);
        stage.show();
        root.requestFocus();
    }

    private Group buildWorld() {
        Group world = new Group();
        PhongMaterial floorMat = TextureFactory.createFloorMaterial();
        PhongMaterial wallMat = TextureFactory.createWallMaterial();
        PhongMaterial pillarMat = TextureFactory.createPillarMaterial();
        PhongMaterial crystalMat = TextureFactory.createCrystalMaterial();
        PhongMaterial pedestalMat = TextureFactory.createPedestalMaterial();
        PhongMaterial portalFrameMat = TextureFactory.createPortalFrameMaterial();
        for (int r = 0; r < worldMap.getRows(); r++) {
            for (int c = 0; c < worldMap.getCols(); c++) {
                double cx = worldMap.tileCenterX(c);
                double cz = worldMap.tileCenterZ(r);
                Box floorTile = new Box(WorldMap.TILE_SIZE, 6.0, WorldMap.TILE_SIZE);
                floorTile.setMaterial(floorMat);
                floorTile.setTranslateX(cx);
                floorTile.setTranslateY(3.0);
                floorTile.setTranslateZ(cz);
                world.getChildren().add(floorTile);
                char cell = worldMap.getCell(r, c);
                if (cell == '#') {
                    Box wall = new Box(WorldMap.TILE_SIZE, WorldMap.WALL_HEIGHT, WorldMap.TILE_SIZE);
                    wall.setMaterial(wallMat);
                    wall.setTranslateX(cx);
                    wall.setTranslateY(-WorldMap.WALL_HEIGHT / 2.0);
                    wall.setTranslateZ(cz);
                    world.getChildren().add(wall);
                } else if (cell == 'P') {
                    Group pillar = createPillar(cx, cz, pillarMat);
                    world.getChildren().add(pillar);
                }
            }
        }
        for (double[] pos : worldMap.findCrystals()) {
            CrystalItem item = createCrystal(pos[0], pos[1], crystalMat, pedestalMat);
            crystals.add(item);
            world.getChildren().add(item.group);
        }
        double[] exitPos = worldMap.findExitPosition();
        Group portal = createPortal(exitPos[0], exitPos[1], portalFrameMat);
        world.getChildren().add(portal);
        playerAvatar = createPlayerAvatar();
        world.getChildren().add(playerAvatar);
        enemyManager.buildEnemies(world, worldMap);
        AmbientLight ambient = new AmbientLight(Color.rgb(58, 66, 84));
        playerLight = new PointLight(Color.rgb(255, 232, 190));
        playerLight.setConstantAttenuation(0.65);
        playerLight.setLinearAttenuation(0.0020);
        playerLight.setQuadraticAttenuation(0.000008);
        PointLight hallLight = new PointLight(Color.rgb(120, 165, 255));
        hallLight.setTranslateX(worldMap.tileCenterX(worldMap.getCols() / 2));
        hallLight.setTranslateY(-140.0);
        hallLight.setTranslateZ(worldMap.tileCenterZ(worldMap.getRows() / 2));
        hallLight.setConstantAttenuation(0.75);
        hallLight.setLinearAttenuation(0.0018);
        hallLight.setQuadraticAttenuation(0.000005);
        portalLight = new PointLight(Color.rgb(220, 60, 70));
        portalLight.setTranslateX(exitPos[0]);
        portalLight.setTranslateY(-65.0);
        portalLight.setTranslateZ(exitPos[1]);
        portalLight.setConstantAttenuation(0.7);
        portalLight.setLinearAttenuation(0.0025);
        portalLight.setQuadraticAttenuation(0.00001);
        world.getChildren().addAll(ambient, playerLight, hallLight, portalLight);
        return world;
    }

    private Group createPillar(double x, double z, PhongMaterial pillarMat) {
        Group group = new Group();
        Cylinder shaft = new Cylinder(WorldMap.PILLAR_RADIUS, WorldMap.WALL_HEIGHT - 16.0);
        shaft.setMaterial(pillarMat);
        shaft.setTranslateY(-(WorldMap.WALL_HEIGHT - 16.0) / 2.0 - 8.0);
        Box base = new Box(WorldMap.PILLAR_RADIUS * 2.4, 8.0, WorldMap.PILLAR_RADIUS * 2.4);
        base.setMaterial(pillarMat);
        base.setTranslateY(-4.0);
        Box capital = new Box(WorldMap.PILLAR_RADIUS * 2.4, 8.0, WorldMap.PILLAR_RADIUS * 2.4);
        capital.setMaterial(pillarMat);
        capital.setTranslateY(-WorldMap.WALL_HEIGHT + 4.0);
        group.getChildren().addAll(base, shaft, capital);
        group.setTranslateX(x);
        group.setTranslateZ(z);
        return group;
    }

    private CrystalItem createCrystal(double x, double z, PhongMaterial crystalMat, PhongMaterial pedestalMat) {
        Group group = new Group();
        Cylinder pedestal = new Cylinder(16.0, 14.0);
        pedestal.setMaterial(pedestalMat);
        pedestal.setTranslateY(-7.0);
        Sphere orb = new Sphere(12.0);
        orb.setMaterial(crystalMat);
        orb.setTranslateY(-38.0);
        group.getChildren().addAll(pedestal, orb);
        group.setTranslateX(x);
        group.setTranslateZ(z);
        return new CrystalItem(group, orb, x, z);
    }

    private Group createPortal(double x, double z, PhongMaterial frameMat) {
        Group group = new Group();
        Cylinder pad = new Cylinder(34.0, 8.0);
        pad.setMaterial(frameMat);
        pad.setTranslateY(-4.0);
        Box leftPost = new Box(12.0, 88.0, 14.0);
        leftPost.setMaterial(frameMat);
        leftPost.setTranslateX(-28.0);
        leftPost.setTranslateY(-44.0);
        Box rightPost = new Box(12.0, 88.0, 14.0);
        rightPost.setMaterial(frameMat);
        rightPost.setTranslateX(28.0);
        rightPost.setTranslateY(-44.0);
        Box topBeam = new Box(68.0, 12.0, 16.0);
        topBeam.setMaterial(frameMat);
        topBeam.setTranslateY(-88.0);
        portalCore = new Sphere(18.0);
        portalCore.setMaterial(TextureFactory.createPortalCoreMaterial(false));
        portalCore.setTranslateY(-46.0);
        group.getChildren().addAll(pad, leftPost, rightPost, topBeam, portalCore);
        group.setTranslateX(x);
        group.setTranslateZ(z);
        return group;
    }

    private Group createPlayerAvatar() {
        Group avatar = new Group();
        Cylinder body = new Cylinder(14.0, 44.0);
        body.setMaterial(TextureFactory.createPlayerBodyMaterial());
        body.setTranslateY(-22.0);
        Sphere head = new Sphere(11.0);
        head.setMaterial(TextureFactory.createPlayerHeadMaterial());
        head.setTranslateY(-54.0);
        Box visor = new Box(14.0, 5.0, 8.0);
        visor.setMaterial(TextureFactory.createVisorMaterial());
        visor.setTranslateY(-55.0);
        visor.setTranslateZ(8.0);
        avatar.getChildren().addAll(body, head, visor);
        avatar.getTransforms().addAll(avatarTranslate, avatarYaw);
        avatar.setVisible(false);
        return avatar;
    }

    private VBox buildHud() {
        statusLabel = new Label();
        statusLabel.setStyle("-fx-background-color: rgba(10, 14, 24, 0.72);" + "-fx-text-fill: #eef4ff;" + "-fx-font-size: 15px;" + "-fx-font-weight: bold;" + "-fx-padding: 10 14;" + "-fx-background-radius: 8;");
        hintLabel = new Label("WASD / ↑↓: шаг   |   Мышь (drag) / ← →: поворот   |   Space: прыжок   |   F: фонарь   |   V: вид 1/3 лицо   |   M: карта   |   R: заново");
        hintLabel.setStyle("-fx-background-color: rgba(10, 14, 24, 0.72);" + "-fx-text-fill: #b9c7df;" + "-fx-font-size: 13px;" + "-fx-padding: 8 14;" + "-fx-background-radius: 8;");
        HBox topBar = new HBox(statusLabel);
        topBar.setAlignment(Pos.TOP_LEFT);
        Region spacer = new Region();
        VBox.setVgrow(spacer, Priority.ALWAYS);
        centerBanner = new Label();
        centerBanner.setVisible(false);
        centerBanner.setStyle("-fx-background-color: rgba(14, 40, 28, 0.88);" + "-fx-text-fill: #8cffc7;" + "-fx-font-size: 24px;" + "-fx-font-weight: bold;" + "-fx-padding: 18 28;" + "-fx-background-radius: 12;" + "-fx-border-color: #42f59b;" + "-fx-border-width: 2;" + "-fx-border-radius: 12;");
        HBox bannerBox = new HBox(centerBanner);
        bannerBox.setAlignment(Pos.CENTER);
        Region spacerBottom = new Region();
        VBox.setVgrow(spacerBottom, Priority.ALWAYS);
        HBox bottomBar = new HBox(hintLabel);
        bottomBar.setAlignment(Pos.BOTTOM_CENTER);
        VBox hud = new VBox(topBar, spacer, bannerBox, spacerBottom, bottomBar);
        hud.setPadding(new Insets(14));
        hud.setMouseTransparent(true);
        return hud;
    }

    private void setupInput(Scene scene, StackPane root) {
        scene.setOnKeyPressed( event -> {
            KeyCode code = event.getCode();
            pressedKeys.add(code);
            if (code == KeyCode.F) {
                flashlightOn = !flashlightOn;
                playerLight.setLightOn(flashlightOn);
                updateHud();
            } else if (code == KeyCode.V) {
                thirdPerson = !thirdPerson;
                playerAvatar.setVisible(thirdPerson);
                updateHud();
            } else if (code == KeyCode.M) {
                toggleMapExpanded();
            } else if (code == KeyCode.R) {
                resetGame();
            } else if (code == KeyCode.SPACE && playerYOffset == 0.0 && !gameWon && !gameLost) {
                verticalVelocity = JUMP_VELOCITY;
            }
        });
        scene.setOnKeyReleased( event -> pressedKeys.remove(event.getCode()));
        root.setOnMousePressed( event -> {
            root.requestFocus();
            lastMouseX = event.getSceneX();
            lastMouseY = event.getSceneY();
        });
        root.setOnMouseDragged( event -> {
            double dx = event.getSceneX() - lastMouseX;
            double dy = event.getSceneY() - lastMouseY;
            lastMouseX = event.getSceneX();
            lastMouseY = event.getSceneY();
            yaw += dx * 0.28;
            pitch = Math.max(-70.0, Math.min(70.0, pitch - dy * 0.22));
        });
    }

    private void resetGame() {
        double[] start = worldMap.findStartPosition();
        playerX = start[0];
        playerZ = start[1];
        playerYOffset = 0.0;
        verticalVelocity = 0.0;
        yaw = 90.0;
        pitch = -4.0;
        walkBobPhase = 0.0;
        elapsedSeconds = 0.0;
        collectedCount = 0;
        portalActive = false;
        gameWon = false;
        gameLost = false;
        playerHp = 3;
        invulnTimer = 0.0;
        enemyManager.reset();
        for (CrystalItem item : crystals) {
            item.collected = false;
            item.orb.setVisible(true);
        }
        portalCore.setMaterial(TextureFactory.createPortalCoreMaterial(false));
        portalLight.setColor(Color.rgb(220, 60, 70));
        centerBanner.setStyle("-fx-background-color: rgba(14, 40, 28, 0.88);" + "-fx-text-fill: #8cffc7;" + "-fx-font-size: 24px;" + "-fx-font-weight: bold;" + "-fx-padding: 18 28;" + "-fx-background-radius: 12;" + "-fx-border-color: #42f59b;" + "-fx-border-width: 2;" + "-fx-border-radius: 12;");
        centerBanner.setVisible(false);
        syncCameraAndAvatar(0.0);
        renderMiniMap();
        updateHud();
    }

    private void update(double dt, double timeSeconds) {
        if (!gameWon && !gameLost) {
            elapsedSeconds += dt;
            if (invulnTimer > 0.0) {
                invulnTimer = Math.max(0.0, invulnTimer - dt);
            }
            handleMovement(dt);
            handleJump(dt);
            checkCrystalsAndPortal();
            boolean hitByEnemy = enemyManager.update(dt, timeSeconds, playerX, playerZ, worldMap);
            if (hitByEnemy && invulnTimer <= 0.0) {
                playerHp--;
                invulnTimer = 1.6;
                if (playerHp <= 0) {
                    gameLost = true;
                    centerBanner.setStyle("-fx-background-color: rgba(52, 12, 18, 0.90);" + "-fx-text-fill: #ff9aa2;" + "-fx-font-size: 24px;" + "-fx-font-weight: bold;" + "-fx-padding: 18 28;" + "-fx-background-radius: 12;" + "-fx-border-color: #ff4d5a;" + "-fx-border-width: 2;" + "-fx-border-radius: 12;");
                    centerBanner.setText("ПОЙМАН СТРАЖЕМ!\nНажмите R для новой игры");
                    centerBanner.setVisible(true);
                }
            }
        }
        for (int i = 0; i < crystals.size(); i++) {
            CrystalItem item = crystals.get(i);
            if (!item.collected) {
                double bob = Math.sin(timeSeconds * 3.0 + i) * 6.0;
                item.orb.setTranslateY(-38.0 + bob);
                item.orb.setRotate(timeSeconds * 65.0);
            }
        }
        double pulse = 1.0 + 0.14 * Math.sin(timeSeconds * (portalActive ? 5.0 : 2.0));
        portalCore.setScaleX(pulse);
        portalCore.setScaleY(pulse);
        portalCore.setScaleZ(pulse);
        syncCameraAndAvatar(timeSeconds);
        renderMiniMap();
        updateHud();
    }

    private void handleMovement(double dt) {
        if (pressedKeys.contains(KeyCode.LEFT) || pressedKeys.contains(KeyCode.Q)) {
            yaw -= TURN_SPEED * dt;
        }
        if (pressedKeys.contains(KeyCode.RIGHT) || pressedKeys.contains(KeyCode.E)) {
            yaw += TURN_SPEED * dt;
        }
        double forwardInput = 0.0;
        double strafeInput = 0.0;
        if (pressedKeys.contains(KeyCode.W) || pressedKeys.contains(KeyCode.UP)) {
            forwardInput += 1.0;
        }
        if (pressedKeys.contains(KeyCode.S) || pressedKeys.contains(KeyCode.DOWN)) {
            forwardInput -= 1.0;
        }
        if (pressedKeys.contains(KeyCode.D)) {
            strafeInput += 1.0;
        }
        if (pressedKeys.contains(KeyCode.A)) {
            strafeInput -= 1.0;
        }
        double yawRad = Math.toRadians(yaw);
        double forwardX = Math.sin(yawRad);
        double forwardZ = Math.cos(yawRad);
        double rightX = Math.cos(yawRad);
        double rightZ = -Math.sin(yawRad);
        double moveX = forwardX * forwardInput + rightX * strafeInput;
        double moveZ = forwardZ * forwardInput + rightZ * strafeInput;
        double len = Math.hypot(moveX, moveZ);
        if (len > 0.0001) {
            moveX = (moveX / len) * MOVE_SPEED * dt;
            moveZ = (moveZ / len) * MOVE_SPEED * dt;
            if (!worldMap.collides(playerX + moveX, playerZ, PLAYER_RADIUS)) {
                playerX += moveX;
            }
            if (!worldMap.collides(playerX, playerZ + moveZ, PLAYER_RADIUS)) {
                playerZ += moveZ;
            }
            if (playerYOffset == 0.0) {
                walkBobPhase += dt * 11.0;
            }
        }
    }

    private void handleJump(double dt) {
        if (playerYOffset > 0.0 || verticalVelocity != 0.0) {
            playerYOffset += verticalVelocity * dt;
            verticalVelocity -= GRAVITY * dt;
            if (playerYOffset <= 0.0) {
                playerYOffset = 0.0;
                verticalVelocity = 0.0;
            }
        }
    }

    private void checkCrystalsAndPortal() {
        for (CrystalItem item : crystals) {
            if (!item.collected) {
                double dist = Math.hypot(playerX - item.x, playerZ - item.z);
                if (dist < 36.0) {
                    item.collected = true;
                    item.orb.setVisible(false);
                    collectedCount++;
                    if (collectedCount == crystals.size()) {
                        portalActive = true;
                        portalCore.setMaterial(TextureFactory.createPortalCoreMaterial(true));
                        portalLight.setColor(Color.rgb(65, 255, 165));
                    }
                }
            }
        }
        if (portalActive) {
            double[] exitPos = worldMap.findExitPosition();
            double distToExit = Math.hypot(playerX - exitPos[0], playerZ - exitPos[1]);
            if (distToExit < 42.0) {
                gameWon = true;
                centerBanner.setText(String.format("ПОБЕДА! Все кристаллы собраны за %.1f сек.\nНажмите R для новой игры", elapsedSeconds));
                centerBanner.setVisible(true);
            }
        }
    }

    private void syncCameraAndAvatar(double timeSeconds) {
        double bobOffset = (playerYOffset == 0.0) ? Math.sin(walkBobPhase) * 2.2 : 0.0;
        double eyeY = -(EYE_HEIGHT + playerYOffset + bobOffset);
        avatarTranslate.setX(playerX);
        avatarTranslate.setY(-playerYOffset);
        avatarTranslate.setZ(playerZ);
        avatarYaw.setAngle(yaw);
        playerLight.setTranslateX(playerX);
        playerLight.setTranslateY(eyeY - 6.0);
        playerLight.setTranslateZ(playerZ);
        if (thirdPerson) {
            double yawRad = Math.toRadians(yaw);
            double backDist = 115.0;
            double camX = playerX - Math.sin(yawRad) * backDist;
            double camZ = playerZ - Math.cos(yawRad) * backDist;
            double camY = -(EYE_HEIGHT + playerYOffset + 42.0);
            camTranslate.setX(camX);
            camTranslate.setY(camY);
            camTranslate.setZ(camZ);
            camYaw.setAngle(yaw);
            camPitch.setAngle(Math.min(pitch - 14.0, 20.0));
        } else {
            camTranslate.setX(playerX);
            camTranslate.setY(eyeY);
            camTranslate.setZ(playerZ);
            camYaw.setAngle(yaw);
            camPitch.setAngle(pitch);
        }
    }

    private void updateHud() {
        String portalState = portalActive ? "ОТКРЫТ (идите к выходу!)" : "закрыт";
        String camMode = thirdPerson ? "3-е лицо" : "1-е лицо";
        String lampState = flashlightOn ? "ВКЛ" : "ВЫКЛ";
        String hearts = "♥".repeat(Math.max(0, playerHp)) + "♡".repeat(Math.max(0, 3 - playerHp));
        String alert = invulnTimer > 0.0 ? "   |   УДАР!" : "";
        statusLabel.setText(String.format(
                "HP: %s   |   Кристаллы: %d / %d   |   Портал: %s   |   Камера: %s   |   Фонарь: %s   |   Время: %.1f с%s",
                hearts, collectedCount, crystals.size(), portalState, camMode, lampState, elapsedSeconds, alert
        ));
    }

private void toggleMapExpanded() {
    if (miniMap != null && rootPane != null) {
        miniMap.toggleExpanded(rootPane);
        renderMiniMap();
    }
}

private void renderMiniMap() {
    if (miniMap == null) {
        return;
    }
    List<double[]> crystalPositions = new ArrayList<>(crystals.size());
    boolean[] crystalCollected = new boolean[crystals.size()];
    for (int i = 0; i < crystals.size(); i++) {
        CrystalItem item = crystals.get(i);
        crystalPositions.add(new double[] { item.x, item.z });
        crystalCollected[i] = item.collected;
    }
    miniMap.render(worldMap, playerX, playerZ, yaw, crystalPositions, crystalCollected, worldMap.findExitPosition(), portalActive, enemyManager.getEnemies(), elapsedSeconds);
}

    public static void main(String[] args) {
        launch(args);
    }
}
