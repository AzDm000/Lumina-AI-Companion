package com.lumina.agent;

/**
 * Dave Mark IAUS-style normalized response curves in [0, 1] plus compensated geometric utility.
 * Replaces magic additive/subtractive constants and hard cliff thresholds.
 */
public final class UtilityCurves {
    private UtilityCurves() {}

    public static double clamp01(double v) {
        if (Double.isNaN(v)) return 0.0;
        return Math.max(0.0, Math.min(1.0, v));
    }

    /** Linear remap from [min, max] -> [0, 1] (supports inverted ranges when min > max). */
    public static double linear(double x, double min, double max) {
        if (Math.abs(max - min) < 1e-9) return x >= max ? 1.0 : 0.0;
        return clamp01((x - min) / (max - min));
    }

    /** Smooth logistic curve centered at midpoint with slope k (k > 0 increases with x; k < 0 decreases). */
    public static double logistic(double x, double midpoint, double k) {
        double z = Math.max(-20.0, Math.min(20.0, -k * (x - midpoint)));
        return 1.0 / (1.0 + Math.exp(z));
    }

    /** Quadratic curve: y = clamp01(((x - min) / (max - min))^exp). */
    public static double quadratic(double x, double min, double max, double exp) {
        double t = linear(x, min, max);
        return clamp01(Math.pow(t, Math.max(0.1, exp)));
    }

    /** Smooth concave Michaelis-Menten saturation curve: x / (x + halfPoint) in [0, 1]. */
    public static double saturate(double x, double halfPoint) {
        if (x <= 0.0 || Double.isNaN(x)) return 0.0;
        double h = Math.max(1e-6, halfPoint);
        return clamp01(x / (x + h));
    }

    /** Gaussian/bell preference centered at ideal with half-width spread. */
    public static double bell(double x, double ideal, double spread) {
        if (spread <= 1e-6) return Math.abs(x - ideal) < 1e-6 ? 1.0 : 0.0;
        double d = (x - ideal) / spread;
        return clamp01(Math.exp(-0.5 * d * d));
    }

    /**
     * Compensated Utility (Dave Mark): prevents multi-factor products from collapsing toward 0.
     * modFactor = 1 - (1 / n); final = product + (1 - product) * modFactor * product
     */
    public static double compensated(double product, int factorCount) {
        double p = clamp01(product);
        if (factorCount <= 1 || p <= 0.0) return p;
        double modFactor = 1.0 - (1.0 / factorCount);
        double makeUp = (1.0 - p) * modFactor;
        return clamp01(p + (makeUp * p));
    }

    /** Convenience: multiply several [0,1] factors and apply IAUS compensation. */
    public static double combine(double... factors) {
        if (factors == null || factors.length == 0) return 0.0;
        double prod = 1.0;
        for (double f : factors) {
            prod *= clamp01(f);
            if (prod <= 1e-9) return 0.0;
        }
        return compensated(prod, factors.length);
    }

    /** Weighted average in [0, 1]. */
    public static double weightedBlend(double... pairsWeightValue) {
        double wSum = 0.0;
        double acc = 0.0;
        for (int i = 0; i + 1 < pairsWeightValue.length; i += 2) {
            double w = Math.max(0.0, pairsWeightValue[i]);
            double v = clamp01(pairsWeightValue[i + 1]);
            wSum += w;
            acc += w * v;
        }
        return wSum > 1e-9 ? clamp01(acc / wSum) : 0.0;
    }
}
