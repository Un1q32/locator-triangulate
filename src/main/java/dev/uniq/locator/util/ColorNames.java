package dev.uniq.locator.util;

/**
 * Turns a locator-bar colour into a stable, human-readable placeholder name.
 */
public final class ColorNames {
    private static final NamedColor[] PALETTE = {
            new NamedColor("Black", 0x000000),
            new NamedColor("Dark Blue", 0x0000AA),
            new NamedColor("Dark Green", 0x00AA00),
            new NamedColor("Dark Aqua", 0x00AAAA),
            new NamedColor("Dark Red", 0xAA0000),
            new NamedColor("Dark Purple", 0xAA00AA),
            new NamedColor("Gold", 0xFFAA00),
            new NamedColor("Gray", 0xAAAAAA),
            new NamedColor("Dark Gray", 0x555555),
            new NamedColor("Blue", 0x5555FF),
            new NamedColor("Green", 0x55FF55),
            new NamedColor("Aqua", 0x55FFFF),
            new NamedColor("Red", 0xFF5555),
            new NamedColor("Light Purple", 0xFF55FF),
            new NamedColor("Yellow", 0xFFFF55),
            new NamedColor("White", 0xFFFFFF)
    };

    /** How far a colour may be from a palette colour and still use just the plain colour name. */
    private static final int PLAIN_NAME_DISTANCE_SQUARED = 45 * 45;

    private ColorNames() {
    }

    public static String placeholderFor(int rgb) {
        rgb &= 0xFFFFFF;
        NamedColor nearest = PALETTE[0];
        int bestDistance = Integer.MAX_VALUE;
        for (NamedColor candidate : PALETTE) {
            int distance = distanceSquared(rgb, candidate.rgb);
            if (distance < bestDistance) {
                bestDistance = distance;
                nearest = candidate;
            }
        }
        if (bestDistance <= PLAIN_NAME_DISTANCE_SQUARED) {
            return nearest.name;
        }
        return nearest.name + " #" + String.format("%06X", rgb);
    }

    /**
     * Brightens very dark locator colours just enough for text to remain readable on the
     * nametag background. Hue is preserved as closely as possible.
     */
    public static int readableRgb(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        if (max >= 96) {
            return rgb & 0xFFFFFF;
        }
        // Blend toward white until the brightest channel reaches a readable level.
        double t = (96.0 - max) / (255.0 - max);
        t = Math.max(0.0, Math.min(1.0, t));
        r = (int) Math.round(r + (255 - r) * t);
        g = (int) Math.round(g + (255 - g) * t);
        b = (int) Math.round(b + (255 - b) * t);
        return ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    public static int red(int rgb) {
        return (rgb >> 16) & 0xFF;
    }

    public static int green(int rgb) {
        return (rgb >> 8) & 0xFF;
    }

    public static int blue(int rgb) {
        return rgb & 0xFF;
    }

    private static int distanceSquared(int a, int b) {
        int dr = ((a >> 16) & 0xFF) - ((b >> 16) & 0xFF);
        int dg = ((a >> 8) & 0xFF) - ((b >> 8) & 0xFF);
        int db = (a & 0xFF) - (b & 0xFF);
        return dr * dr + dg * dg + db * db;
    }

    private record NamedColor(String name, int rgb) {
    }
}
