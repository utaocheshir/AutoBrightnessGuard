package com.banoku.oplus.autobrightness;

import java.util.Locale;

/**
 * Pure helper functions for ColorOS 17 brightness math, isolated from LibXposed API classes
 * so they remain safely unit-testable on JVM and lightweight inside system_server.
 */
public final class BrightnessMath {

    public static final float NIGHT_MIN_FLOOR_NITS = 8.5f;
    public static final float MAX_AUX_INDOOR_LUX = 200.0f;
    public static final float AUX_DEADBAND_LUX = 10.0f;

    public static final float LOW_LUX_STABILIZER_CEILING = 20.0f;
    public static final float LOW_LUX_FAST_ESCAPE_LUX = 28.0f;
    public static final float LOW_LUX_MIN_DEADBAND = 5.0f;
    public static final long LOW_LUX_HOLD_MS = 2500L;
    public static final long LOW_LUX_SESSION_RESET_MS = 20_000L;

    public static final int DEFAULT_DARK_MIX_MAIN_PCT = 15;
    public static final float DEFAULT_DARK_MIX_AUX_CEILING = 5.0f;
    public static final float DEFAULT_DARK_MIX_BREAKOUT_LUX = 75.0f;
    public static final float DARK_MIX_RAMP_SPAN_LUX = 10.0f;

    public static final int CURVE_POINT_COUNT = 7;
    public static final float MIN_CURVE_NIT = 2.0f;
    public static final float MAX_CURVE_NIT = 3500.0f;
    public static final float MAX_CUSTOM_FLOOR_NIT = 150.0f;

    /**
     * Canonical 7-point ambient lux breakpoints spanning dark room -> bright sunlight.
     * Encodes into < 48 bytes in SystemProperties (well inside Android's 91-byte limit).
     */
    public static final float[] CURVE_ANCHOR_LUX = new float[] {
            0f, 5f, 25f, 100f, 500f, 2000f, 10000f
    };

    public static final float[] DEFAULT_CURVE_NITS = new float[] {
            8.5f, 14f, 28f, 70f, 155f, 320f, 600f
    };

    private BrightnessMath() { }

    public static final class CurveConfig {
        public final boolean enabled;
        public final float[] nits;

        public CurveConfig(boolean enabled, float[] nits) {
            this.enabled = enabled;
            this.nits = nits;
        }
    }

    public static final class DarkMixConfig {
        public final int mainWeightPct;
        public final float auxDarkCeilingLux;
        public final float reflectionBreakoutLux;

        public DarkMixConfig(int mainWeightPct, float auxDarkCeilingLux, float reflectionBreakoutLux) {
            this.mainWeightPct = mainWeightPct;
            this.auxDarkCeilingLux = auxDarkCeilingLux;
            this.reflectionBreakoutLux = reflectionBreakoutLux;
        }
    }

    public static final class LowLuxState {
        public float anchorLux = Float.NaN;
        public long lastCallMs = 0L;
        public long pendingSinceMs = 0L;
        public int pendingDir = 0;
        public boolean settling = false;

        public void reset() {
            anchorLux = Float.NaN;
            lastCallMs = 0L;
            pendingSinceMs = 0L;
            pendingDir = 0;
            settling = false;
        }
    }

    public static DarkMixConfig parseDarkMixConfig(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return new DarkMixConfig(
                    DEFAULT_DARK_MIX_MAIN_PCT,
                    DEFAULT_DARK_MIX_AUX_CEILING,
                    DEFAULT_DARK_MIX_BREAKOUT_LUX
            );
        }
        String[] parts = raw.trim().split(",");
        if (parts.length < 3) {
            return new DarkMixConfig(
                    DEFAULT_DARK_MIX_MAIN_PCT,
                    DEFAULT_DARK_MIX_AUX_CEILING,
                    DEFAULT_DARK_MIX_BREAKOUT_LUX
            );
        }
        int mainPct = Math.round(parseFloatBounded(parts[0], DEFAULT_DARK_MIX_MAIN_PCT, 0f, 100f));
        float auxMax = parseFloatBounded(parts[1], DEFAULT_DARK_MIX_AUX_CEILING, 1f, 25f);
        float breakout = parseFloatBounded(parts[2], DEFAULT_DARK_MIX_BREAKOUT_LUX, 20f, 150f);
        return new DarkMixConfig(mainPct, auxMax, breakout);
    }

    public static String serializeDarkMixConfig(int mainWeightPct, float auxDarkCeilingLux, float reflectionBreakoutLux) {
        int pct = Math.max(0, Math.min(100, mainWeightPct));
        int aux = Math.round(clamp(auxDarkCeilingLux, 1f, 25f));
        int brk = Math.round(clamp(reflectionBreakoutLux, 20f, 150f));
        return pct + "," + aux + "," + brk;
    }

    /**
     * Dark-room MAIN + AUX mixer:
     * - When rear AUX sensor sees darkness (<= auxDarkCeilingLux) and front MAIN is below
     *   reflectionBreakoutLux, mixes MAIN * w + AUX * (1 - w) instead of ColorOS's max(MAIN, AUX),
     *   neutralizing screen-reflection feedback off the user's face.
     * - Smoothly ramps w -> 100% across [auxDarkCeilingLux .. auxDarkCeilingLux + 10 lx]
     *   so crossing the ambient threshold produces zero sudden brightness step.
     * - Immediately exits to raw MAIN at >= reflectionBreakoutLux (bright room / covered AUX).
     */
    public static float computeDarkRoomMixedLux(float mainLux, float auxLux, DarkMixConfig cfg) {
        if (cfg == null || Float.isNaN(mainLux) || Float.isInfinite(mainLux) || mainLux < 0f
                || Float.isNaN(auxLux) || Float.isInfinite(auxLux) || auxLux < 0f) {
            return mainLux;
        }
        if (mainLux >= cfg.reflectionBreakoutLux) {
            return mainLux;
        }
        float baseWeight = clamp(cfg.mainWeightPct / 100f, 0f, 1f);
        float ramp = 0f;
        if (auxLux > cfg.auxDarkCeilingLux) {
            ramp = clamp((auxLux - cfg.auxDarkCeilingLux) / DARK_MIX_RAMP_SPAN_LUX, 0f, 1f);
        }
        float effectiveMainWeight = baseWeight + (1.0f - baseWeight) * ramp;
        if (effectiveMainWeight >= 0.999f) {
            return mainLux;
        }
        return mainLux * effectiveMainWeight + auxLux * (1.0f - effectiveMainWeight);
    }

    /**
     * Suppresses dark-room under-display MAIN sensor oscillation caused by OLED screen content
     * (upward spikes when high_pwm_rgb is ON, or downward over-subtraction dips when OFF).
     *
     * While anchored in darkness (<= 20 lx), swings within max(5 lx, anchor * 0.45) are locked out,
     * larger moderate swings require 2.5s of sustained same-direction signal before converging via EMA,
     * and genuine room lighting (>= 28 lx) exits immediately.
     */
    public static float stabilizeDarkRoomMainLux(LowLuxState state, float mainLux, long nowMs) {
        return stabilizeDarkRoomMainLux(state, mainLux, nowMs, LOW_LUX_FAST_ESCAPE_LUX);
    }

    public static float stabilizeDarkRoomMainLux(
            LowLuxState state,
            float mainLux,
            long nowMs,
            float fastEscapeLux
    ) {
        if (state == null || Float.isNaN(mainLux) || Float.isInfinite(mainLux) || mainLux < 0f) {
            return mainLux;
        }

        float escapeThreshold = Math.max(LOW_LUX_STABILIZER_CEILING + 2.0f, fastEscapeLux);
        boolean sessionExpired = state.lastCallMs <= 0L || (nowMs - state.lastCallMs) > LOW_LUX_SESSION_RESET_MS;
        state.lastCallMs = nowMs;

        if (mainLux >= escapeThreshold) {
            state.anchorLux = Float.NaN;
            state.pendingSinceMs = 0L;
            state.pendingDir = 0;
            state.settling = false;
            return mainLux;
        }

        if (Float.isNaN(state.anchorLux) || sessionExpired) {
            state.pendingSinceMs = 0L;
            state.pendingDir = 0;
            state.settling = false;
            if (mainLux <= LOW_LUX_STABILIZER_CEILING) {
                state.anchorLux = mainLux;
                return mainLux;
            }
            state.anchorLux = Float.NaN;
            return mainLux;
        }

        float anchor = state.anchorLux;
        float delta = mainLux - anchor;
        float absDelta = Math.abs(delta);
        float deadband = Math.max(LOW_LUX_MIN_DEADBAND, anchor * 0.45f);
        int dir = delta > 0f ? 1 : (delta < 0f ? -1 : 0);

        if (state.settling) {
            if (dir != 0 && dir != state.pendingDir && absDelta > deadband) {
                // Trend reversed sharply before settling finished -> restart hold check
                state.settling = false;
                state.pendingSinceMs = nowMs;
                state.pendingDir = dir;
                return anchor;
            }
            float next = stepAuxEma(anchor, mainLux, 0.30f);
            state.anchorLux = next;
            if (Math.abs(mainLux - next) <= 0.75f) {
                state.anchorLux = mainLux;
                state.settling = false;
                state.pendingSinceMs = 0L;
                state.pendingDir = 0;
            }
            if (state.anchorLux > LOW_LUX_STABILIZER_CEILING && mainLux > LOW_LUX_STABILIZER_CEILING) {
                float out = state.anchorLux;
                state.anchorLux = Float.NaN;
                state.settling = false;
                state.pendingSinceMs = 0L;
                state.pendingDir = 0;
                return out;
            }
            return state.anchorLux;
        }

        if (absDelta <= deadband) {
            state.pendingSinceMs = 0L;
            state.pendingDir = 0;
            return anchor;
        }

        if (state.pendingSinceMs == 0L || state.pendingDir != dir) {
            state.pendingSinceMs = nowMs;
            state.pendingDir = dir;
            return anchor;
        }

        if ((nowMs - state.pendingSinceMs) < LOW_LUX_HOLD_MS) {
            return anchor;
        }

        // Sustained ambient change confirmed -> smoothly converge to new light level
        state.settling = true;
        float next = stepAuxEma(anchor, mainLux, 0.30f);
        state.anchorLux = next;
        if (next > LOW_LUX_STABILIZER_CEILING && mainLux > LOW_LUX_STABILIZER_CEILING) {
            state.anchorLux = Float.NaN;
            state.settling = false;
            state.pendingSinceMs = 0L;
            state.pendingDir = 0;
        }
        return next;
    }

    /**
     * Smooths indoor auxLux > mainLux spikes via a proportional blend (60% toward auxLux)
     * rather than crushing rear sensor input down to mainLux.
     */
    public static float smoothIndoorAuxLux(float mainLux, float auxLux) {
        if (Float.isNaN(mainLux) || Float.isNaN(auxLux) || mainLux < 0f || auxLux <= mainLux) {
            return auxLux;
        }
        if (mainLux >= MAX_AUX_INDOOR_LUX) {
            return auxLux;
        }
        return mainLux + (auxLux - mainLux) * 0.60f;
    }

    /**
     * Exponential Moving Average (EMA) step for smooth temporal transitions on dual sensor output.
     */
    public static float stepAuxEma(float prevSmoothedLux, float targetLux, float alpha) {
        if (Float.isNaN(targetLux)) {
            return prevSmoothedLux;
        }
        if (Float.isNaN(prevSmoothedLux) || prevSmoothedLux < 0f) {
            return targetLux;
        }
        float a = clamp(alpha, 0.05f, 1.0f);
        return prevSmoothedLux + a * (targetLux - prevSmoothedLux);
    }

    /**
     * Returns true only when rear aux sensor meaningfully exceeds front sensor above noise floor.
     */
    public static boolean shouldSmoothIndoorAuxLux(float mainLux, float auxLux) {
        return !Float.isNaN(mainLux)
                && !Float.isNaN(auxLux)
                && mainLux >= 0f
                && mainLux < MAX_AUX_INDOOR_LUX
                && (auxLux - mainLux) > AUX_DEADBAND_LUX
                && auxLux > (mainLux * 1.15f);
    }

    public static final int SENSOR_TYPE_LIGHT = 5;
    public static final int SENSOR_TYPE_PROXIMITY = 8;

    public static final int HANDLE_STATE_UNKNOWN = 0;
    public static final int HANDLE_STATE_IGNORE = 1;
    public static final int HANDLE_STATE_PWM = 2;
    public static final int HANDLE_STATE_MAIN = 3;
    public static final int HANDLE_STATE_AUX = 4;

    public static boolean shouldRaiseNitFloor(float nit, float floorNits) {
        return !Float.isNaN(nit) && nit > 0f && floorNits > 0f && nit < (floorNits - 0.05f);
    }

    /**
     * Classifies a system_server SensorEventQueue handle into MAIN, AUX, PWM, or IGNORE
     * while NEVER touching tcs3720 Proximity (TYPE_PROXIMITY), gesture/phone prox, Wise_RGB, CCT,
     * pocket, or ToF/laser sensors.
     */
    public static int classifySensorRole(int sensorType, String rawName, String rawStringType) {
        if (sensorType == SENSOR_TYPE_PROXIMITY) {
            return HANDLE_STATE_IGNORE;
        }
        String name = rawName != null ? rawName.toLowerCase(Locale.US) : "";
        String st = rawStringType != null ? rawStringType.toLowerCase(Locale.US) : "";

        if (st.contains("proximity") || name.contains("proximity")
                || st.contains("prox") || name.contains("prox")
                || st.contains("cct") || name.contains("cct")
                || st.contains("wise_rgb") || name.contains("wise_rgb") || name.contains("wise rgb")
                || st.contains("pocket") || name.contains("pocket")
                || st.contains("flight") || name.contains("flight")
                || st.contains("tof") || name.contains("tof")
                || st.contains("laser") || name.contains("laser")
                || st.contains("flicker") || name.contains("flicker")
                || st.contains("spectral") || name.contains("spectral")
                || st.contains("camera") || name.contains("camera")
                || st.contains("flashlight") || name.contains("flashlight")) {
            return HANDLE_STATE_IGNORE;
        }

        if (st.contains("high_pwm") || name.contains("high_pwm") || name.contains("high pwm")) {
            return HANDLE_STATE_PWM;
        }

        boolean looksLikeLight = sensorType == SENSOR_TYPE_LIGHT
                || st.contains("light") || name.contains("light")
                || st.contains("als") || name.contains("als")
                || st.contains("lux") || name.contains("lux")
                || st.contains("ambient") || name.contains("ambient");
        if (!looksLikeLight) {
            return HANDLE_STATE_IGNORE;
        }

        if (st.contains("light_rear") || st.contains("rear_light")
                || st.contains("rear") || name.contains("rear")
                || st.contains("back") || name.contains("back")
                || st.contains("aux") || name.contains("aux")) {
            return HANDLE_STATE_AUX;
        }

        if (sensorType == SENSOR_TYPE_LIGHT) {
            return HANDLE_STATE_MAIN;
        }

        return HANDLE_STATE_IGNORE;
    }

    /**
     * Strictly matches the under-display High-PWM ambient channel (qti.sensor.high_pwm_rgb)
     * while NEVER blocking tcs3720 Proximity (TYPE_PROXIMITY), Wise_RGB, CCT, or pocket/ToF sensors.
     */
    public static boolean isTargetPwmSensor(int sensorType, String rawName, String rawStringType) {
        return classifySensorRole(sensorType, rawName, rawStringType) == HANDLE_STATE_PWM;
    }

    public static float parseFloatBounded(String raw, float defaultVal, float minVal, float maxVal) {
        if (raw == null || raw.trim().isEmpty()) {
            return defaultVal;
        }
        try {
            float parsed = Float.parseFloat(raw.trim());
            if (Float.isNaN(parsed) || Float.isInfinite(parsed)) {
                return defaultVal;
            }
            return clamp(parsed, minVal, maxVal);
        } catch (NumberFormatException ignored) {
            return defaultVal;
        }
    }

    public static CurveConfig parseCurveConfig(String raw) {
        float[] fallback = copyDefaults();
        if (raw == null || raw.trim().isEmpty()) {
            return new CurveConfig(false, fallback);
        }
        String trimmed = raw.trim();
        int colonIdx = trimmed.indexOf(':');
        if (colonIdx <= 0 || colonIdx >= trimmed.length() - 1) {
            return new CurveConfig(false, fallback);
        }
        boolean enabled = "1".equals(trimmed.substring(0, colonIdx).trim())
                || "true".equalsIgnoreCase(trimmed.substring(0, colonIdx).trim());
        String[] parts = trimmed.substring(colonIdx + 1).split(",");
        if (parts.length != CURVE_POINT_COUNT) {
            return new CurveConfig(false, fallback);
        }
        float[] parsed = new float[CURVE_POINT_COUNT];
        for (int i = 0; i < CURVE_POINT_COUNT; i++) {
            try {
                float val = Float.parseFloat(parts[i].trim());
                if (Float.isNaN(val) || Float.isInfinite(val)) {
                    return new CurveConfig(false, fallback);
                }
                parsed[i] = clamp(val, MIN_CURVE_NIT, MAX_CURVE_NIT);
            } catch (NumberFormatException e) {
                return new CurveConfig(false, fallback);
            }
        }
        return new CurveConfig(enabled, enforceMonotonic(parsed));
    }

    public static String serializeCurveConfig(boolean enabled, float[] nits) {
        float[] source = (nits != null && nits.length == CURVE_POINT_COUNT)
                ? enforceMonotonic(nits)
                : copyDefaults();
        StringBuilder sb = new StringBuilder(enabled ? "1:" : "0:");
        for (int i = 0; i < CURVE_POINT_COUNT; i++) {
            if (i > 0) sb.append(',');
            float v = clamp(source[i], MIN_CURVE_NIT, MAX_CURVE_NIT);
            float rounded = Math.round(v * 10f) / 10f;
            if (Math.abs(rounded - Math.round(rounded)) < 0.05f) {
                sb.append(Math.round(rounded));
            } else {
                sb.append(String.format(Locale.US, "%.1f", rounded));
            }
        }
        return sb.toString();
    }

    public static float[] enforceMonotonic(float[] nits) {
        float[] out = new float[CURVE_POINT_COUNT];
        float prev = MIN_CURVE_NIT;
        for (int i = 0; i < CURVE_POINT_COUNT; i++) {
            float v = (nits != null && i < nits.length && !Float.isNaN(nits[i]))
                    ? nits[i]
                    : DEFAULT_CURVE_NITS[i];
            v = clamp(v, prev, MAX_CURVE_NIT);
            out[i] = v;
            prev = v;
        }
        return out;
    }

    /**
     * Smooth perceptual piecewise-linear interpolation in log1p(lux) space across the
     * anchor points, matching human eye brightness perception in indoor 0..100 lux bands.
     */
    public static float interpolatePiecewiseLogLux(float lux, float[] luxAnchors, float[] nitValues) {
        if (luxAnchors == null || nitValues == null || luxAnchors.length == 0
                || luxAnchors.length != nitValues.length) {
            return NIGHT_MIN_FLOOR_NITS;
        }
        if (Float.isNaN(lux) || lux <= luxAnchors[0]) {
            return nitValues[0];
        }
        int last = luxAnchors.length - 1;
        if (lux >= luxAnchors[last]) {
            return nitValues[last];
        }
        double targetLog = Math.log1p(lux);
        for (int i = 0; i < last; i++) {
            float x0 = luxAnchors[i];
            float x1 = luxAnchors[i + 1];
            if (lux <= x1) {
                double l0 = Math.log1p(x0);
                double l1 = Math.log1p(x1);
                double span = l1 - l0;
                float t = span > 1e-6 ? (float) ((targetLog - l0) / span) : 0f;
                return nitValues[i] + t * (nitValues[i + 1] - nitValues[i]);
            }
        }
        return nitValues[last];
    }

    public static String formatNitArray(float[] nits) {
        if (nits == null || nits.length != CURVE_POINT_COUNT) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < CURVE_POINT_COUNT; i++) {
            if (i > 0) sb.append(',');
            float v = clamp(nits[i], MIN_CURVE_NIT, MAX_CURVE_NIT);
            float rounded = Math.round(v * 10f) / 10f;
            if (Math.abs(rounded - Math.round(rounded)) < 0.05f) {
                sb.append(Math.round(rounded));
            } else {
                sb.append(String.format(Locale.US, "%.1f", rounded));
            }
        }
        return sb.toString();
    }

    public static float[] parseNitArray(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String[] parts = raw.trim().split(",");
        if (parts.length != CURVE_POINT_COUNT) {
            return null;
        }
        float[] parsed = new float[CURVE_POINT_COUNT];
        for (int i = 0; i < CURVE_POINT_COUNT; i++) {
            try {
                float val = Float.parseFloat(parts[i].trim());
                if (Float.isNaN(val) || Float.isInfinite(val)) {
                    return null;
                }
                parsed[i] = clamp(val, 0f, MAX_CURVE_NIT);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return parsed;
    }

    /**
     * Estimates physical screen brightness in nits from normalized Android brightness fraction [0..1]
     * using perceptual gamma (~2.2) across [minNit..maxNit].
     */
    public static float estimateScreenNits(float fraction, float minNit, float maxNit) {
        if (Float.isNaN(fraction) || Float.isInfinite(fraction)) {
            return Math.max(0f, minNit);
        }
        float clamped = clamp(fraction, 0f, 1f);
        if (clamped <= 0f) {
            return 0f;
        }
        float low = Math.max(1.0f, minNit);
        float high = Math.max(low + 50f, maxNit);
        return (float) (low + (high - low) * Math.pow(clamped, 2.2));
    }

    public static float[] copyDefaults() {
        float[] copy = new float[CURVE_POINT_COUNT];
        System.arraycopy(DEFAULT_CURVE_NITS, 0, copy, 0, CURVE_POINT_COUNT);
        return copy;
    }

    private static float clamp(float val, float minVal, float maxVal) {
        return Math.max(minVal, Math.min(maxVal, val));
    }
}

