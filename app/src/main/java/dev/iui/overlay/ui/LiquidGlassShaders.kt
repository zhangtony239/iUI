package dev.iui.overlay.ui

/**
 * Pure procedural AGSL shaders for iOS 27 Liquid Glass aesthetics (API 33+).
 * Zero cross-window blur, zero screenshots — crisp and consistent on every ROM.
 * All shaders output premultiplied alpha for clean Skia compositing.
 */
object LiquidGlassShaders {

    /**
     * Vertical Liquid Glass volume capsule with:
     * - Anti-aliased pill SDF
     * - Subtle outer ambient lip shadow (reads on both white and black content)
     * - Smoked translucent glass track
     * - Bright pearlescent liquid fill rising from the bottom with glossy meniscus
     * - Directional Fresnel rim specular highlight
     */
    const val LIQUID_GLASS_VOLUME_AGSL: String = """
        uniform float2 uSize;
        uniform float2 uCapsuleCenter;
        uniform float2 uCapsuleSize;
        uniform float uFill;
        uniform float uAlpha;
        uniform float uHighlightBoost;

        float sdRoundBox(float2 p, float2 b, float r) {
            float2 q = abs(p) - b + float2(r);
            return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
        }

        half4 main(float2 fragCoord) {
            float2 p = fragCoord - uCapsuleCenter;
            float2 halfSize = max(uCapsuleSize * 0.5, float2(1.0, 1.0));
            float radius = min(halfSize.x, halfSize.y);
            float d = sdRoundBox(p, halfSize, radius);

            // Soft outer halo shadow to ground the glass against bright apps
            float shadowMask = exp(-max(d, 0.0) * 0.22) * step(0.0, d) * 0.16;

            // Main capsule anti-aliased silhouette
            float inside = 1.0 - smoothstep(-0.85, 0.85, d);

            // Normalized position inside capsule (-1..1)
            float2 n = p / halfSize;
            float ny = clamp((halfSize.y - p.y) / max(halfSize.y * 2.0, 1.0), 0.0, 1.0);

            // Lighter, airier iOS 27 smoked frosted glass track
            float3 trackBase = mix(float3(0.24, 0.25, 0.28), float3(0.36, 0.37, 0.40), 0.5 - 0.5 * n.x);
            float trackAlpha = 0.50;

            // Soft vertical sheen + subtle liquid caustic inside track
            float c = ny * 1.35 - n.x * 0.22 - 0.70;
            float caustic = exp(-(c * c) * 7.5) * 0.12;
            trackBase += float3(caustic * 0.90, caustic * 0.94, caustic);

            // Liquid fill rising from bottom with clean glossy edge
            float fillHeight = clamp(uFill, 0.0, 1.0);
            float fillEdge = 1.0 - smoothstep(fillHeight - 0.008, fillHeight + 0.008, ny);
            float m = (ny - fillHeight) / 0.018;
            float meniscus = exp(-(m * m)) * step(0.02, fillHeight) * step(fillHeight, 0.99);

            // Crisp milky-white translucent liquid fill matching iOS
            float3 fillColor = mix(float3(0.92, 0.93, 0.96), float3(0.995, 0.997, 1.0), 0.5 - 0.25 * n.x);
            fillColor += float3(meniscus * 0.14);
            float fillAlpha = 0.92;

            // Composite track and fill
            float3 innerRgb = mix(trackBase, fillColor, fillEdge);
            float innerAlpha = mix(trackAlpha, fillAlpha, fillEdge);

            // Crisp Liquid Glass Fresnel rim highlight wrapping the pill contour
            float rimDist = abs(d + 0.85);
            float rimBand = exp(-rimDist * 1.05);
            float dirLight = clamp(0.48 + 0.38 * (-n.x * 0.55 - n.y * 0.65), 0.22, 1.0);
            float rimStrength = rimBand * (0.48 + 0.36 * dirLight + 0.26 * uHighlightBoost);

            // Hairline specular inner gleam along top curve and left/right walls
            float specLine = exp(-abs(d + 1.35) * 1.75) * clamp(-n.y * 0.55 + abs(n.x) * 0.45 + 0.15, 0.0, 1.0) * 0.36;

            innerRgb = mix(innerRgb, float3(1.0), clamp(rimStrength * 0.72 + specLine, 0.0, 0.88));
            innerAlpha = clamp(innerAlpha + rimStrength * 0.32, 0.0, 0.98);

            // Delicate dark hairline right outside the glass edge for separation on pure white UI
            float outerRim = exp(-abs(d) * 1.6) * 0.15;

            float finalAlpha = clamp(inside * innerAlpha + shadowMask * (1.0 - inside) + outerRim * (1.0 - inside) * 0.55, 0.0, 1.0) * clamp(uAlpha, 0.0, 1.0);
            float3 rgb = mix(float3(0.05, 0.05, 0.07), innerRgb, inside);

            return half4(rgb * finalAlpha, finalAlpha);
        }
    """

    /**
     * Bottom Home Indicator Bar with smooth light/dark adaptive inversion,
     * subtle opposing edge contrast halo, and Liquid Glass Fresnel highlight.
     */
    const val LIQUID_GLASS_HOME_BAR_AGSL: String = """
        uniform float2 uSize;
        uniform float2 uCapsuleCenter;
        uniform float2 uCapsuleSize;
        uniform float uDarkBarAmount;
        uniform float uAlpha;
        uniform float uDragGlow;

        float sdRoundBox(float2 p, float2 b, float r) {
            float2 q = abs(p) - b + float2(r);
            return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
        }

        half4 main(float2 fragCoord) {
            float2 p = fragCoord - uCapsuleCenter;
            float2 halfSize = max(uCapsuleSize * 0.5, float2(1.0, 1.0));
            float radius = min(halfSize.x, halfSize.y);
            float d = sdRoundBox(p, halfSize, radius);

            float inside = 1.0 - smoothstep(-0.75, 0.75, d);
            float2 n = p / halfSize;

            // Light bar (for dark background) vs dark smoked bar (for light background)
            float3 lightRgb = mix(float3(0.95, 0.96, 0.99), float3(1.0, 1.0, 1.0), clamp(0.5 - n.y * 0.5, 0.0, 1.0));
            float3 darkRgb  = mix(float3(0.10, 0.11, 0.14), float3(0.04, 0.05, 0.07), clamp(0.5 + n.y * 0.5, 0.0, 1.0));
            float3 barRgb = mix(lightRgb, darkRgb, clamp(uDarkBarAmount, 0.0, 1.0));

            // Liquid glass top rim & subtle drag glow
            float rim = exp(-abs(d + 0.65) * 1.65) * clamp(0.35 - n.y * 0.65, 0.0, 1.0);
            float sheen = mix(0.28, 0.16, clamp(uDarkBarAmount, 0.0, 1.0)) + uDragGlow * 0.28;
            barRgb = mix(barRgb, float3(1.0), clamp(rim * sheen, 0.0, 0.65));

            // Soft opposing halo outside the bar so mid-tone/noisy wallpapers stay crisp
            float haloFalloff = exp(-max(d, 0.0) * 0.48) * step(0.0, d);
            float3 haloRgb = mix(float3(0.0, 0.0, 0.0), float3(1.0, 1.0, 1.0), clamp(uDarkBarAmount, 0.0, 1.0));
            float haloAlpha = haloFalloff * mix(0.20, 0.14, clamp(uDarkBarAmount, 0.0, 1.0));

            float innerAlpha = mix(0.88, 0.84, clamp(uDarkBarAmount, 0.0, 1.0)) + uDragGlow * 0.10;
            innerAlpha = clamp(innerAlpha, 0.0, 0.96);

            float outAlpha = clamp(inside * innerAlpha + (1.0 - inside) * haloAlpha, 0.0, 1.0) * clamp(uAlpha, 0.0, 1.0);
            float3 outRgb = mix(haloRgb, barRgb, inside);

            return half4(outRgb * outAlpha, outAlpha);
        }
    """

    /**
     * Two independent solid-black left-edge bezel recesses (Volume Up & Volume Down).
     *
     * Profile fitted directly from 120fps real iOS capture (`082215`):
     * - `super-Gaussian` `exp(-(u / 0.73)^5.0)` achieved RMSE = 0.0104 (vs 0.0344 for quintic).
     * - Gentle ~12.8° shoulder slope (shoulder ≈ 0.042H vs old steep 0.022H).
     * - 100% solid pure black sliding straight horizontally from `x = 0` (zero ghosting).
     */
    const val RECESSED_MASK_AGSL: String = """
        uniform float2 uSize;
        uniform float uCenterUpY;
        uniform float uCenterDownY;
        uniform float uHalfHeight;
        uniform float uDepthUp;
        uniform float uDepthDown;

        float appleBezelProfile(float y, float centerY, float halfH) {
            float u = abs(y - centerY) / max(halfH, 1.0);
            if (u >= 1.0) return 0.0;
            float s = u / 0.73;
            float s2 = s * s;
            float s5 = s2 * s2 * s;
            // Normalize so profile touches exact 0.0 at u = 1.0 with zero cutoff seam
            float raw = exp(-s5);
            float e = 1.0 / 0.73;
            float e2 = e * e;
            float edge = exp(-(e2 * e2 * e));
            return clamp((raw - edge) / (1.0 - edge), 0.0, 1.0);
        }

        half4 main(float2 fragCoord) {
            float pUp = appleBezelProfile(fragCoord.y, uCenterUpY, uHalfHeight);
            float pDown = appleBezelProfile(fragCoord.y, uCenterDownY, uHalfHeight);
            float edgeX = max(uDepthUp * pUp, uDepthDown * pDown);
            float solid = 1.0 - smoothstep(edgeX - 0.65, edgeX + 0.65, fragCoord.x);
            return half4(0.0, 0.0, 0.0, clamp(solid, 0.0, 1.0));
        }
    """
}
