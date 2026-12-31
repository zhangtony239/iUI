package dev.iui.overlay.ui

/**
 * AGSL shaders for iOS 27 Liquid Glass aesthetics (API 33+).
 * Volume capsule composites over native system `BackgroundBlurDrawable` (with
 * graceful fallback tint when cross-window blur is disabled). All shaders
 * output premultiplied alpha for clean Skia compositing.
 */
object LiquidGlassShaders {

    /**
     * Vertical Liquid Glass volume capsule tuned directly against native 1080p
     * `dev.idroid.panel` captures (both narrow & wide states, light & mid-tone UI):
     * - Crisp ~1.1px pill SDF anti-aliasing
     * - Measured 2D-Gaussian ambient shadow (narrow: σ=13.4px, 9.3% side / ~4.5–5.2% tip; wide: σ=30px, 7.2%)
     * - Translucent smoked neutral glass track layered over system background blur
     *   (automatically falls back to denser tint when `uBlurActive == 0`)
     * - Pixel-space razor-sharp (~1.3px) liquid fill boundary + thin 1px meniscus glint
     * - Directional dark refractive outer bezel (asymmetric depth, gently relieved at top crown)
     * - Concentrated top-arch glass specular crown + delicate bottom bounce & wide-pill side glint
     */
    const val LIQUID_GLASS_VOLUME_AGSL: String = """
        uniform float2 uSize;
        uniform float2 uCapsuleCenter;
        uniform float2 uCapsuleSize;
        uniform float uFill;
        uniform float uAlpha;
        uniform float uHighlightBoost;
        uniform float uScale;
        uniform float uBlurActive;
        uniform float uHorizontal;
        uniform float uDarkMode;
        uniform float uDragShadow;

        float sdRoundBox(float2 p, float2 b, float r) {
            float2 q = abs(p) - b + float2(r);
            return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
        }

        float2 capsuleNormal(float2 p, float2 b, float r) {
            float2 q = abs(p) - b + float2(r);
            float2 s = float2(p.x >= 0.0 ? 1.0 : -1.0, p.y >= 0.0 ? 1.0 : -1.0);
            if (q.x > 0.0 && q.y > 0.0) {
                return normalize(q) * s;
            }
            return (q.x > q.y) ? float2(s.x, 0.0) : float2(0.0, s.y);
        }

        half4 main(float2 fragCoord) {
            float sc = max(uScale, 0.5);
            float2 p = fragCoord - uCapsuleCenter;
            float2 halfSize = max(uCapsuleSize * 0.5, float2(1.0, 1.0));
            float radius = min(halfSize.x, halfSize.y);
            float d = sdRoundBox(p, halfSize, radius);
            float2 nrm = capsuleNormal(p, halfSize, radius);

            // Razor-sharp ~1.1px silhouette anti-aliasing
            float inside = 1.0 - smoothstep(-0.55, 0.55, d);

            // Pixel-space liquid surface (~1.3px crisp edge regardless of capsule length)
            float horiz = clamp(uHorizontal, 0.0, 1.0);
            float fullLen = mix(max(halfSize.y * 2.0, 1.0), max(halfSize.x * 2.0, 1.0), horiz);
            float coordFromStart = mix(halfSize.y - p.y, p.x + halfSize.x, horiz);
            float fillHeight = clamp(uFill, 0.0, 1.0);
            float fillPx = coordFromStart - fillHeight * fullLen;
            float fillEdge = 1.0 - smoothstep(-0.65, 0.65, fillPx);

            // Clean neutral glass track layered over system BackgroundBlurDrawable.
            // Light mode keeps the measured smoked tint; dark mode lifts pure black to ~RGB(47,47,47)
            // using pure white at 18.4% alpha when native blur is active (retains dark fallback when off).
            float blurOn = clamp(uBlurActive, 0.0, 1.0);
            float darkOn = clamp(uDarkMode, 0.0, 1.0);
            float3 lightTrackRgb = mix(float3(0.14, 0.14, 0.155), float3(0.10, 0.10, 0.115), blurOn);
            float3 darkTrackRgb = mix(float3(0.14, 0.14, 0.155), float3(1.0, 1.0, 1.0), blurOn);
            float3 trackRgb = mix(lightTrackRgb, darkTrackRgb, darkOn);
            float lightTrackAlpha = mix(0.49, 0.44, blurOn);
            float darkTrackAlpha = mix(0.49, 0.184, blurOn);
            float trackAlpha = mix(lightTrackAlpha, darkTrackAlpha, darkOn);

            // Crisp milky-white translucent liquid fill (subtle blurred hue bleed-through when active)
            float3 fillRgb = float3(0.99, 0.995, 1.0);
            float fillAlpha = mix(0.85, 0.80, blurOn);

            // Hairline 1px bright meniscus glint right along the top liquid edge
            float activeMen = step(0.015, fillHeight) * step(fillHeight, 0.985);
            float m = (fillPx + 0.65 * sc) / (0.75 * sc);
            float meniscus = exp(-(m * m)) * activeMen * 0.16;
            fillRgb = clamp(fillRgb + float3(meniscus), 0.0, 1.0);

            float3 bodyRgb = mix(trackRgb, fillRgb, fillEdge);
            float bodyAlpha = mix(trackAlpha, fillAlpha, fillEdge);

            // Directional Liquid Glass specular crown seated INSIDE the dark outer bezel
            float minHalf = min(halfSize.x, halfSize.y);
            float wideT = smoothstep(16.0 * sc, 52.0 * sc, minHalf);
            float topFacing = clamp(-nrm.y, 0.0, 1.0);
            float botFacing = clamp(nrm.y, 0.0, 1.0);
            float sideFacing = abs(nrm.x);

            float top2 = topFacing * topFacing;
            float top3 = top2 * topFacing;
            float bot3 = botFacing * botFacing * botFacing;

            float specDist = (d + 1.55 * sc) / (0.72 * sc);
            float specLine = exp(-(specDist * specDist));

            // Jewel-like inner top arch sheen (focused on narrow pill, crisp arc on wide pill)
            float crownDist = (d + 1.65 * sc) / (1.85 * sc);
            float crownGlow = exp(-(crownDist * crownDist)) * top2 * topFacing * (1.0 - wideT * 0.55);
            float topArc = specLine * mix(top2, topFacing, 0.35) * mix(0.66, 0.84, wideT);
            float botArc = specLine * bot3 * 0.24;
            // Keep narrow side walls crisp & unwashed; allow delicate glint on expanded wide pill
            float sideGlint = specLine * (sideFacing * sideFacing) * mix(0.04, 0.28, wideT);

            float specTotal = clamp(topArc + crownGlow * 0.72 + botArc + sideGlint + specLine * uHighlightBoost * 0.20, 0.0, 0.90);
            bodyRgb = mix(bodyRgb, float3(1.0), specTotal * mix(0.88, 0.48, fillEdge));
            bodyAlpha = clamp(bodyAlpha + specTotal * 0.26 * (1.0 - fillEdge * 0.6), 0.0, 0.98);

            // Crisp ~1.2px directional dark refractive bezel right on the capsule contour
            // Slightly deeper on right/bottom walls, relieved at the top crown so specular sparkles cleanly
            float bezelDist = (d + 0.15 * sc) / (0.62 * sc);
            float bezelBand = exp(-(bezelDist * bezelDist));
            float bezelDir = clamp(0.68 + 0.34 * (nrm.x * 0.72 + nrm.y * 0.40), 0.42, 1.0);
            float crownRelief = 1.0 - top3 * 0.62;
            float bezelAlpha = clamp(bezelBand * bezelDir * crownRelief * mix(0.56, 0.66, fillEdge), 0.0, 0.78);
            bodyRgb = mix(bodyRgb, float3(0.04, 0.04, 0.055), bezelAlpha);
            bodyAlpha = clamp(bezelAlpha + bodyAlpha * (1.0 - bezelAlpha), 0.0, 0.98);

            // Measured iOS 2D-Gaussian ambient shadow (fitted from pure-white REF, RMSE = 0.25%):
            // - Narrow: sigma = 13.4px @ 1080p (~4.9dp), side peak = 9.3%, top = 4.5%, bottom = 5.2%
            // - Wide:   sigma = 30.0px @ 1080p (~10.9dp), peak = 7.2%
            // - Landscape drag (fitted from screenshot, RMSE = 0.0032):
            //   large soft halo sigma = 62.3px @ 1080p (~22.6dp), below = 8.2%, above ~6.8%, ends ~3.6%
            float dragT = clamp(uDragShadow, 0.0, 1.0);
            float baseSigma = mix(13.4, 30.0, wideT);
            float shadowSigma = mix(baseSigma, 62.3, dragT) * sc;
            float endBase = mix(0.48, 0.56, clamp(nrm.y * 0.5 + 0.5, 0.0, 1.0));
            float endAtten = mix(endBase, 1.0, wideT);
            float longSideFacing = mix(sideFacing, abs(nrm.y), horiz);
            float sideFactor = mix(endAtten, 1.0, longSideFacing * longSideFacing);
            float baseShadowAmp = mix(0.093, 0.072, wideT) * sideFactor;
            float dragEndAtten = mix(0.44, 1.0, longSideFacing * longSideFacing);
            float dragVertBias = mix(1.0, mix(0.82, 1.0, clamp(nrm.y * 0.5 + 0.5, 0.0, 1.0)), horiz);
            float dragShadowAmp = 0.084 * dragEndAtten * dragVertBias;
            float shadowAmp = mix(baseShadowAmp, dragShadowAmp, dragT);
            float sNorm = max(d, 0.0) / max(shadowSigma, 1.0);
            float ambientShadow = exp(-(sNorm * sNorm)) * step(0.0, d) * shadowAmp;

            float finalAlpha = clamp(inside * bodyAlpha + (1.0 - inside) * ambientShadow, 0.0, 1.0) * clamp(uAlpha, 0.0, 1.0);
            float3 rgb = mix(float3(0.0, 0.0, 0.0), bodyRgb, inside);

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
        uniform float uStrokeAlpha;
        uniform float uScale;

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

        float appleBezelProfileSlope(float y, float centerY, float halfH) {
            float h = max(halfH, 1.0);
            float dy = y - centerY;
            float u = abs(dy) / h;
            if (u >= 1.0) return 0.0;
            float s = u / 0.73;
            float s2 = s * s;
            float s4 = s2 * s2;
            float s5 = s4 * s;
            float e = 1.0 / 0.73;
            float e2 = e * e;
            float edge = exp(-(e2 * e2 * e));
            float dfdu = (-5.0 * s4 / 0.73) * exp(-s5) / (1.0 - edge);
            float sgn = (dy >= 0.0) ? 1.0 : -1.0;
            return dfdu * (sgn / h);
        }

        half4 main(float2 fragCoord) {
            float sc = max(uScale, 0.5);
            float pUp = appleBezelProfile(fragCoord.y, uCenterUpY, uHalfHeight);
            float pDown = appleBezelProfile(fragCoord.y, uCenterDownY, uHalfHeight);
            float xUp = uDepthUp * pUp;
            float xDown = uDepthDown * pDown;
            bool useUp = xUp >= xDown;
            float edgeX = useUp ? xUp : xDown;
            float activeP = useUp ? pUp : pDown;
            float slope = useUp
                ? uDepthUp * appleBezelProfileSlope(fragCoord.y, uCenterUpY, uHalfHeight)
                : uDepthDown * appleBezelProfileSlope(fragCoord.y, uCenterDownY, uHalfHeight);

            float solid = clamp(1.0 - smoothstep(edgeX - 0.65, edgeX + 0.65, fragCoord.x), 0.0, 1.0);

            // Dark-mode subtle white rim calibrated from real iOS capture (`black_mask_darkmode`):
            // - Peak ~32/255 (~12.6% pure white alpha) so it vanishes unobtrusively on brighter content
            // - FWHM ~4.07px @ 1080p, seated mostly outer (L50 ≈ -1.18px, R50 ≈ +2.90px)
            // - Uses approximate perpendicular distance and fades cleanly toward tips & retracted state
            float dn = (fragCoord.x - edgeX) / sqrt(1.0 + slope * slope);
            float band = smoothstep(-1.9 * sc, -0.55 * sc, dn) * (1.0 - smoothstep(1.6 * sc, 4.3 * sc, dn));
            float tipFade = mix(0.32, 1.0, smoothstep(0.08, 0.55, activeP));
            float revealFade = smoothstep(0.15 * sc, 1.4 * sc, edgeX);
            float strokeA = clamp(band * tipFade * revealFade * clamp(uStrokeAlpha, 0.0, 1.0) * 0.126, 0.0, 1.0);

            // Composite pure white (1,1,1,strokeA) over solid black (0,0,0,solid) in premultiplied alpha
            float outA = clamp(strokeA + solid * (1.0 - strokeA), 0.0, 1.0);
            return half4(strokeA, strokeA, strokeA, outA);
        }
    """
}
