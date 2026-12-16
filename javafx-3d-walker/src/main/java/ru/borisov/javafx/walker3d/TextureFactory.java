package ru.borisov.javafx.walker3d;

import javafx.scene.image.PixelWriter;
import javafx.scene.image.WritableImage;
import javafx.scene.paint.Color;
import javafx.scene.paint.PhongMaterial;

public final class TextureFactory {

    private TextureFactory() {
    }

    public static PhongMaterial createFloorMaterial() {
        WritableImage img = new WritableImage(64, 64);
        PixelWriter pw = img.getPixelWriter();
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 64; x++) {
                boolean border = x < 2 || y < 2 || x == 32 || y == 32;
                boolean checker = ((x / 32) + (y / 32)) % 2 == 0;
                Color color;
                if (border) {
                    color = Color.rgb(34, 38, 46);
                } else if (checker) {
                    color = Color.rgb(66, 74, 88);
                } else {
                    color = Color.rgb(54, 61, 73);
                }
                pw.setColor(x, y, color);
            }
        }
        PhongMaterial material = new PhongMaterial();
        material.setDiffuseMap(img);
        material.setSpecularColor(Color.rgb(90, 100, 120));
        material.setSpecularPower(24.0);
        return material;
    }

    public static PhongMaterial createWallMaterial() {
        WritableImage img = new WritableImage(64, 64);
        PixelWriter pw = img.getPixelWriter();
        for (int y = 0; y < 64; y++) {
            int row = y / 16;
            int offset = (row % 2 == 0) ? 0 : 16;
            for (int x = 0; x < 64; x++) {
                boolean mortarH = (y % 16) == 0;
                boolean mortarV = ((x + offset) % 32) == 0;
                Color color;
                if (mortarH || mortarV) {
                    color = Color.rgb(44, 42, 46);
                } else {
                    int shade = ((x * 7 + y * 13) % 14) - 7;
                    color = Color.rgb(108 + shade, 84 + shade, 74 + shade);
                }
                pw.setColor(x, y, color);
            }
        }
        PhongMaterial material = new PhongMaterial();
        material.setDiffuseMap(img);
        material.setSpecularColor(Color.rgb(60, 55, 55));
        material.setSpecularPower(12.0);
        return material;
    }

    public static PhongMaterial createPillarMaterial() {
        PhongMaterial material = new PhongMaterial(Color.rgb(165, 160, 150));
        material.setSpecularColor(Color.rgb(210, 205, 195));
        material.setSpecularPower(32.0);
        return material;
    }

    public static PhongMaterial createCrystalMaterial() {
        PhongMaterial material = new PhongMaterial(Color.rgb(40, 225, 255));
        material.setSpecularColor(Color.WHITE);
        material.setSpecularPower(72.0);
        return material;
    }

    public static PhongMaterial createPedestalMaterial() {
        PhongMaterial material = new PhongMaterial(Color.rgb(80, 86, 98));
        material.setSpecularColor(Color.rgb(150, 160, 175));
        material.setSpecularPower(28.0);
        return material;
    }

    public static PhongMaterial createPortalFrameMaterial() {
        PhongMaterial material = new PhongMaterial(Color.rgb(55, 58, 72));
        material.setSpecularColor(Color.rgb(180, 185, 210));
        material.setSpecularPower(40.0);
        return material;
    }

    public static PhongMaterial createPortalCoreMaterial(boolean active) {
        PhongMaterial material = new PhongMaterial(active ? Color.rgb(50, 255, 155) : Color.rgb(170, 45, 55));
        material.setSpecularColor(Color.WHITE);
        material.setSpecularPower(active ? 80.0 : 16.0);
        return material;
    }

    public static PhongMaterial createPlayerBodyMaterial() {
        PhongMaterial material = new PhongMaterial(Color.rgb(65, 135, 220));
        material.setSpecularColor(Color.rgb(180, 210, 255));
        material.setSpecularPower(30.0);
        return material;
    }

    public static PhongMaterial createPlayerHeadMaterial() {
        PhongMaterial material = new PhongMaterial(Color.rgb(235, 200, 165));
        material.setSpecularColor(Color.rgb(255, 235, 215));
        material.setSpecularPower(24.0);
        return material;
    }

    public static PhongMaterial createVisorMaterial() {
        PhongMaterial material = new PhongMaterial(Color.rgb(30, 240, 220));
        material.setSpecularColor(Color.WHITE);
        material.setSpecularPower(64.0);
        return material;
    }
    
    public static PhongMaterial createEnemyBodyMaterial() {
        PhongMaterial material = new PhongMaterial(Color.rgb(185, 34, 48));
        material.setSpecularColor(Color.rgb(255, 145, 145));
        material.setSpecularPower(36.0);
        return material;
    }
    
    public static PhongMaterial createEnemyEyeMaterial() {
        PhongMaterial material = new PhongMaterial(Color.rgb(255, 190, 35));
        material.setSpecularColor(Color.WHITE);
        material.setSpecularPower(80.0);
        return material;
    }
}
