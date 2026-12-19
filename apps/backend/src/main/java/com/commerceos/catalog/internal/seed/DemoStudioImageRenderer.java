package com.commerceos.catalog.internal.seed;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;

/**
 * Generates clean, original studio-lit product visuals (`640x800` portrait 4:5) in-JVM with zero
 * third-party logos, copyrighted marks, or external asset dependencies, ready for
 * {@code SafeImageProcessor} sanitization and MinIO object persistence.
 */
final class DemoStudioImageRenderer {

    private static final int WIDTH = 640;
    private static final int HEIGHT = 800;

    enum Motif {
        KNIT_TOP,
        TRACK_SHELL,
        MOVEMENT_SHORTS,
        CREW_SOCKS,
        KIT_DUFFEL,
        CANVAS_TOTE,
        TABLE_RUNNER,
        UTILITY_APRON,
        LINEN_CUSHION
    }

    private DemoStudioImageRenderer() {}

    static byte[] renderStudioJpeg(Motif motif, Color primaryTone, Color secondaryTone, Color backdropTop) {
        BufferedImage img = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);

            Color backdropBottom = darken(backdropTop, 0.06f);
            g.setPaint(new GradientPaint(0, 0, backdropTop, 0, HEIGHT, backdropBottom));
            g.fillRect(0, 0, WIDTH, HEIGHT);

            // Subtle plinth shadow beneath subject
            g.setColor(new Color(0, 0, 0, 22));
            g.fillOval(WIDTH / 2 - 170, HEIGHT - 150, 340, 44);

            switch (motif) {
                case KNIT_TOP -> drawKnitTop(g, primaryTone, secondaryTone);
                case TRACK_SHELL -> drawTrackShell(g, primaryTone, secondaryTone);
                case MOVEMENT_SHORTS -> drawShorts(g, primaryTone, secondaryTone);
                case CREW_SOCKS -> drawCrewSocks(g, primaryTone, secondaryTone);
                case KIT_DUFFEL -> drawDuffel(g, primaryTone, secondaryTone);
                case CANVAS_TOTE -> drawCanvasTote(g, primaryTone, secondaryTone);
                case TABLE_RUNNER -> drawTableRunner(g, primaryTone, secondaryTone);
                case UTILITY_APRON -> drawUtilityApron(g, primaryTone, secondaryTone);
                case LINEN_CUSHION -> drawLinenCushion(g, primaryTone, secondaryTone);
            }
        } finally {
            g.dispose();
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(32_768);
        try {
            ImageIO.write(img, "jpg", out);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to encode studio demonstration JPEG.", ex);
        }
        return out.toByteArray();
    }

    private static void drawKnitTop(Graphics2D g, Color body, Color trim) {
        g.setColor(body);
        int[] xs = {200, 110, 145, 200, 200, 440, 440, 495, 530, 440, 370, 270};
        int[] ys = {185, 260, 330, 295, 610, 610, 295, 330, 260, 185, 165, 165};
        g.fillPolygon(xs, ys, xs.length);

        // Collar & vertical architectural stripe detail
        g.setColor(trim);
        g.setStroke(new BasicStroke(10f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.drawArc(265, 145, 110, 52, 180, 180);
        g.fillRect(216, 210, 16, 370);
        g.setColor(lighten(body, 0.08f));
        g.fillRect(244, 210, 8, 370);
    }

    private static void drawTrackShell(Graphics2D g, Color body, Color trim) {
        g.setColor(body);
        int[] xs = {210, 105, 130, 195, 195, 445, 445, 510, 535, 430, 365, 275};
        int[] ys = {175, 265, 440, 420, 620, 620, 420, 440, 265, 175, 145, 145};
        g.fillPolygon(xs, ys, xs.length);

        // High collar & front storm zip
        g.setColor(darken(body, 0.14f));
        g.fillRoundRect(265, 135, 110, 48, 12, 12);
        g.setColor(trim);
        g.setStroke(new BasicStroke(5f));
        g.drawLine(320, 175, 320, 620);
        g.drawLine(230, 325, 410, 325);
    }

    private static void drawShorts(Graphics2D g, Color body, Color trim) {
        g.setColor(body);
        int[] xs = {195, 445, 475, 345, 320, 295, 165};
        int[] ys = {225, 225, 565, 565, 415, 565, 565};
        g.fillPolygon(xs, ys, xs.length);

        g.setColor(darken(body, 0.18f));
        g.fillRect(195, 225, 250, 38);
        g.setColor(trim);
        g.setStroke(new BasicStroke(4f));
        g.drawLine(178, 300, 170, 540);
        g.drawLine(462, 300, 470, 540);
    }

    private static void drawCrewSocks(Graphics2D g, Color body, Color trim) {
        drawSingleSock(g, 215, 195, body, trim);
        drawSingleSock(g, 335, 220, darken(body, 0.08f), trim);
    }

    private static void drawSingleSock(Graphics2D g, int x, int y, Color body, Color trim) {
        g.setColor(body);
        g.fillRoundRect(x, y, 84, 300, 24, 24);
        g.fillRoundRect(x, y + 250, 145, 76, 36, 36);
        g.setColor(trim);
        g.fillRect(x, y + 28, 84, 14);
        g.fillRect(x, y + 52, 84, 14);
    }

    private static void drawDuffel(Graphics2D g, Color body, Color trim) {
        g.setColor(trim);
        g.setStroke(new BasicStroke(14f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.drawArc(235, 240, 170, 120, 0, 180);

        g.setColor(body);
        g.fill(new RoundRectangle2D.Float(130, 310, 380, 260, 44, 44));
        g.setColor(darken(body, 0.16f));
        g.fill(new RoundRectangle2D.Float(170, 370, 300, 145, 24, 24));
        g.setColor(trim);
        g.fillRect(235, 310, 18, 260);
        g.fillRect(387, 310, 18, 260);
    }

    private static void drawCanvasTote(Graphics2D g, Color body, Color trim) {
        g.setColor(trim);
        g.setStroke(new BasicStroke(14f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.drawArc(235, 165, 170, 220, 0, 180);

        g.setColor(body);
        int[] xs = {170, 470, 445, 195};
        int[] ys = {275, 275, 620, 620};
        g.fillPolygon(xs, ys, 4);

        g.setColor(darken(body, 0.12f));
        g.fillRect(195, 535, 250, 85);
        g.setColor(trim);
        g.setStroke(new BasicStroke(4f));
        g.drawLine(250, 275, 250, 535);
        g.drawLine(390, 275, 390, 535);
    }

    private static void drawTableRunner(Graphics2D g, Color body, Color trim) {
        g.setColor(body);
        g.fillRoundRect(160, 170, 320, 460, 16, 16);

        g.setColor(trim);
        for (int y = 225; y <= 575; y += 70) {
            g.fillRect(160, y, 320, 14);
        }
        g.setColor(lighten(body, 0.08f));
        g.fillRect(210, 170, 220, 460);
        g.setColor(trim);
        g.fillRect(210, 575, 220, 18);
    }

    private static void drawUtilityApron(Graphics2D g, Color body, Color trim) {
        g.setColor(trim);
        g.setStroke(new BasicStroke(10f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.drawArc(245, 140, 150, 130, 0, 180);
        g.drawLine(170, 370, 115, 420);
        g.drawLine(470, 370, 525, 420);

        g.setColor(body);
        int[] xs = {230, 410, 470, 470, 170, 170};
        int[] ys = {205, 205, 370, 625, 625, 370};
        g.fillPolygon(xs, ys, 6);

        g.setColor(darken(body, 0.14f));
        g.fillRoundRect(220, 415, 200, 130, 12, 12);
        g.setColor(trim);
        g.setStroke(new BasicStroke(3f));
        g.drawLine(320, 415, 320, 545);
    }

    private static void drawLinenCushion(Graphics2D g, Color body, Color trim) {
        g.setColor(body);
        g.fillRoundRect(145, 215, 350, 350, 36, 36);
        g.setColor(darken(body, 0.1f));
        g.setStroke(new BasicStroke(6f));
        g.drawRoundRect(158, 228, 324, 324, 28, 28);

        g.setColor(trim);
        g.fillRect(145, 365, 350, 48);
    }

    private static Color darken(Color color, float factor) {
        return new Color(
                Math.max(0, Math.round(color.getRed() * (1f - factor))),
                Math.max(0, Math.round(color.getGreen() * (1f - factor))),
                Math.max(0, Math.round(color.getBlue() * (1f - factor))));
    }

    private static Color lighten(Color color, float factor) {
        return new Color(
                Math.min(255, Math.round(color.getRed() + (255 - color.getRed()) * factor)),
                Math.min(255, Math.round(color.getGreen() + (255 - color.getGreen()) * factor)),
                Math.min(255, Math.round(color.getBlue() + (255 - color.getBlue()) * factor)));
    }
}
