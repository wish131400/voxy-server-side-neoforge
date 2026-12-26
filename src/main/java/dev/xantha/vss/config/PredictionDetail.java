package dev.xantha.vss.config;

import java.util.Locale;

/** Screen-space prediction budget, independent of the worker thread limit. */
public enum PredictionDetail {
    LOW(4.0, false),
    NORMAL(2.0, true),
    HIGH(1.5, true),
    EXTREME(1.0, true);

    private static final PredictionDetail[] OPTIONS = values();
    public final double pixelsPerQuad;
    public final boolean refineWhenIdle;

    PredictionDetail(double pixelsPerQuad, boolean refineWhenIdle) {
        this.pixelsPerQuad = pixelsPerQuad;
        this.refineWhenIdle = refineWhenIdle;
    }

    public String configName() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static PredictionDetail fromName(String name) {
        return switch (name == null ? "" : name.trim().toLowerCase(Locale.ROOT)) {
            case "low" -> LOW;
            case "high" -> HIGH;
            case "extreme" -> EXTREME;
            default -> NORMAL;
        };
    }

    public static PredictionDetail option(int index) {
        return index >= 0 && index < OPTIONS.length ? OPTIONS[index] : NORMAL;
    }

    // Keep hand-edited extreme configurations intact when saving other options.
    public static int maxOption(String configured) {
        return fromName(configured) == EXTREME ? EXTREME.ordinal() : HIGH.ordinal();
    }
}
