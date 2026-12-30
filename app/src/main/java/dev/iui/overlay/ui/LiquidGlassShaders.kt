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
            float shadowMask = exp(-max(d, 0.0) * 0.28) * step(0.0, d) * 0.24;

            // Main capsule anti-aliased silhouette
            float inside = 1.0 - smoothstep(-0.85, 0.85, d);

            // Normalized position inside capsule (-1..1)
            float2 n = p / halfSize;
            float ny = clamp((halfSize.y - p.y) / max(halfSize.y * 2.0, 1.0), 0.0, 1.0);

            // Translucent smoked liquid-glass track
            float3 trackBase = mix(float3(0.08, 0.09, 0.12), float3(0.16, 0.18, 0.23), 0.5 - 0.5 * n.x);
            float trackAlpha = 0.58;

            // Subtle silk diagonal refraction caustic inside track
            float c = ny * 1.4 - n.x * 0.25 - 0.72;
            float caustic = exp(-(c * c) * 9.0) * 0.10;
            trackBase += float3(caustic * 0.85, caustic * 0.92, caustic);

            // Liquid fill rising from bottom with soft rounded meniscus transition
            float fillHeight = clamp(uFill, 0.0, 1.0);
            float fillEdge = 1.0 - smoothstep(fillHeight - 0.014, fillHeight + 0.014, ny);
            float m = (ny - fillHeight) / 0.022;
            float meniscus = exp(-(m * m)) * step(0.02, fillHeight) * step(fillHeight, 0.99);

            // Pearlescent bright liquid fill tint
            float3 fillColor = mix(float3(0.88, 0.90, 0.95), float3(0.99, 0.995, 1.0), 0.45 - 0.35 * n.x);
            fillColor += float3(meniscus * 0.22);
            float fillAlpha = 0.93;

            // Composite track and fill
            float3 innerRgb = mix(trackBase, fillColor, fillEdge);
            float innerAlpha = mix(trackAlpha, fillAlpha, fillEdge);

            // Fresnel bevel rim hugging the inner capsule boundary
            float rimDist = abs(d + 0.9);
            float rimBand = exp(-rimDist * 1.10);
            float dirLight = clamp(0.42 + 0.38 * (-n.x * 0.75 - n.y * 0.55), 0.15, 1.0);
            float rimStrength = rimBand * (0.42 + 0.35 * dirLight + 0.28 * uHighlightBoost);

            // Subtle top-left specular gleam
            float specLine = exp(-abs(d + 1.4) * 1.65) * clamp(-n.x * 0.65 - n.y * 0.45 + 0.25, 0.0, 1.0) * 0.35;

            innerRgb = mix(innerRgb, float3(1.0), clamp(rimStrength * 0.65 + specLine, 0.0, 0.82));
            innerAlpha = clamp(innerAlpha + rimStrength * 0.28, 0.0, 0.98);

            // Outer hairline dark border for crisp separation on pure white wallpapers
            float outerRim = exp(-abs(d) * 1.45) * 0.16;

            float finalAlpha = clamp(inside * innerAlpha + shadowMask * (1.0 - inside) + outerRim * (1.0 - inside) * 0.5, 0.0, 1.0) * clamp(uAlpha, 0.0, 1.0);
            float3 rgb = mix(float3(0.02, 0.02, 0.03), innerRgb, inside);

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
     * Left-edge inward-curving black recessed bezel mask used to indicate
     * sustained hardware volume button hold.
     */
    const val RECESSED_MASK_AGSL: String = """
        uniform float2 uSize;
        uniform float uCenterY;
        uniform float uHalfHeight;
        uniform float uDepth;
        uniform float uIntensity;

        half4 main(float2 fragCoord) {
            float t = clamp(abs(fragCoord.y - uCenterY) / max(uHalfHeight, 1.0), 0.0, 1.0);
            float bell = 0.5 + 0.5 * cos(3.14159265 * t);
            float profile = pow(max(bell, 0.0), 1.65);

            float edgeX = uDepth * profile;
            float solid = 1.0 - smoothstep(edgeX - 0.85, edgeX + 0.85, fragCoord.x);

            // Subtle optical recessed falloff right past the curved black edge
            float distOut = max(fragCoord.x - edgeX, 0.0);
            float feather = exp(-distOut * 0.36) * step(0.05, profile) * 0.22;

            float alpha = clamp(solid + (1.0 - solid) * feather, 0.0, 1.0) * clamp(uIntensity, 0.0, 1.0);
            return half4(0.0, 0.0, 0.0, alpha);
        }
    """
}
