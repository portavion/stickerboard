package com.portavion.stickerboard

import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Send-time GPU shader effects applied on demand in the keyboard.
 *
 * Shaders never add an outline of their own; the sticker's saved look (`Cutout` or `DieCut`)
 * controls whether a border is present.
 */
enum class StickerFx(
    val id: String,
    val labelRes: Int,
    val badge: String,
    val colorA: Int,
    val colorB: Int,
    val frameCount: Int,
    val loopMs: Int,
    val needsSdf: Boolean,
    val padMaxW: Float,
    val padMaxH: Float,
    val padTopBias: Float,
) {
    None(
        id = "none",
        labelRes = R.string.fx_normal,
        badge = "",
        colorA = 0xFFFFFF,
        colorB = 0xFFFFFF,
        frameCount = 1,
        loopMs = 0,
        needsSdf = false,
        padMaxW = 1.0f,
        padMaxH = 1.0f,
        padTopBias = 0.50f,
    ),
    Hellfire(
        id = "hellfire",
        labelRes = R.string.fx_hellfire,
        badge = "\uD83D\uDD25",
        colorA = 0xFF5A0A,
        colorB = 0x8A0C04,
        frameCount = 28,
        loopMs = 1400,
        needsSdf = true,
        padMaxW = 0.74f,
        padMaxH = 0.70f,
        padTopBias = 0.52f,
    ),
    LoveCrush(
        id = "love_hearts",
        labelRes = R.string.fx_love_crush,
        badge = "\uD83D\uDC95",
        colorA = 0xFF66A3,
        colorB = 0xCC1055,
        frameCount = 28,
        loopMs = 1400,
        needsSdf = true,
        padMaxW = 0.76f,
        padMaxH = 0.74f,
        padTopBias = 0.48f,
    ),
    Kirakira(
        id = "sparkle_glint",
        labelRes = R.string.fx_kirakira,
        badge = "\u2728",
        colorA = 0xFFE366,
        colorB = 0xFF7CE5,
        frameCount = 28,
        loopMs = 1400,
        needsSdf = true,
        padMaxW = 0.78f,
        padMaxH = 0.78f,
        padTopBias = 0.50f,
    ),
    Polychrome(
        id = "balatro_foil",
        labelRes = R.string.fx_polychrome,
        badge = "\uD83C\uDCCF",
        colorA = 0xFF5CD6,
        colorB = 0x4DF0FF,
        frameCount = 28,
        loopMs = 1400,
        needsSdf = false,
        padMaxW = 0.90f,
        padMaxH = 0.90f,
        padTopBias = 0.50f,
    ),
    Glitch(
        id = "glitch_vhs",
        labelRes = R.string.fx_glitch,
        badge = "\uD83D\uDCFA",
        colorA = 0xFF1E7A,
        colorB = 0x00F0FF,
        frameCount = 28,
        loopMs = 1400,
        needsSdf = false,
        padMaxW = 0.84f,
        padMaxH = 0.92f,
        padTopBias = 0.50f,
    ),
    AcidMelt(
        id = "acid_melt",
        labelRes = R.string.fx_acid_melt,
        badge = "\uD83E\uDEE0",
        colorA = 0xC26BFF,
        colorB = 0x42F5D7,
        frameCount = 28,
        loopMs = 1400,
        needsSdf = false,
        padMaxW = 0.88f,
        padMaxH = 0.84f,
        padTopBias = 0.34f,
    ),
    Intensifies(
        id = "intensifies",
        labelRes = R.string.fx_intensifies,
        badge = "\uD83D\uDCA2",
        colorA = 0xFFFFFF,
        colorB = 0x8899FF,
        frameCount = 25,
        loopMs = 1000,
        needsSdf = false,
        padMaxW = 0.88f,
        padMaxH = 0.88f,
        padTopBias = 0.50f,
    ),
    SadRain(
        id = "sad_rain",
        labelRes = R.string.fx_sad_rain,
        badge = "\uD83C\uDF27\uFE0F",
        colorA = 0x7BA4DB,
        colorB = 0x2F3B58,
        frameCount = 28,
        loopMs = 1400,
        needsSdf = true,
        padMaxW = 0.72f,
        padMaxH = 0.63f,
        padTopBias = 0.79f,
    );

    /** Per-frame duration in milliseconds for animated WebP encoding. */
    val frameDurationMs: Int
        get() = if (frameCount <= 1) 0 else (loopMs / frameCount).coerceAtLeast(40)

    /**
     * Per-frame duration in milliseconds for animated GIF89a encoding (centisecond-aligned 20–25 FPS
     * so GIFs can afford 448×448 resolution and per-frame palettes without excessive size).
     */
    val gifFrameDurationMs: Int
        get() = if (loopMs <= 0) 0 else frameDurationMs

    /** Number of frames rendered for animated GIF89a encoding across [loopMs]. */
    val gifFrameCount: Int
        get() = if (loopMs <= 0) 1 else (loopMs / gifFrameDurationMs).coerceAtLeast(1)

    /** GLSL ES 3.00 fragment shader source for this effect. */
    fun fragmentShader(): String = FX_COMMON_GLSL + "\n" + when (this) {
        None -> SHADER_NONE
        Hellfire -> SHADER_HELLFIRE
        LoveCrush -> SHADER_LOVE_HEARTS
        Kirakira -> SHADER_SPARKLE_GLINT
        Polychrome -> SHADER_BALATRO_FOIL
        Glitch -> SHADER_GLITCH_VHS
        AcidMelt -> SHADER_ACID_MELT
        Intensifies -> SHADER_INTENSIFIES
        SadRain -> SHADER_SAD_RAIN
    }

    companion object {
        /** All selectable effects excluding [None]. */
        val effects: List<StickerFx> get() = entries.filter { it != None }

        /** Looks up an effect by its stable [id], returning [None] if unknown. */
        fun fromId(id: String?): StickerFx = entries.firstOrNull { it.id == id } ?: None
    }
}

internal const val FX_SDF_OUTER_RADIUS = 96f
internal const val FX_SDF_INNER_RADIUS = 64f

/**
 * Computes a packed RGBA8 signed-distance texture from [argb] pixels of size [width] by [height].
 *
 * Channel R stores outer Euclidean distance normalized over [outerRadiusPx], and channel G stores
 * inner Euclidean distance normalized over [innerRadiusPx]. Both match the uniforms expected by
 * [StickerFx.fragmentShader].
 */
fun buildFxSdfRgba(
    argb: IntArray,
    width: Int,
    height: Int,
    outerRadiusPx: Float = FX_SDF_OUTER_RADIUS * (width / 512f),
    innerRadiusPx: Float = FX_SDF_INNER_RADIUS * (width / 512f),
): ByteArray {
    val n = width * height
    require(argb.size == n)
    val outerSq = squaredEuclideanDistanceTransform(argb, width, height)
    val inverted = IntArray(n) { i ->
        if ((argb[i] ushr 24) > 127) 0 else 0xFF000000.toInt()
    }
    val innerSq = squaredEuclideanDistanceTransform(inverted, width, height)
    val invOut = 1f / outerRadiusPx.coerceAtLeast(1f)
    val invIn = 1f / innerRadiusPx.coerceAtLeast(1f)
    val rgba = ByteArray(n * 4)
    for (i in 0 until n) {
        val dOut = min(1f, sqrt(outerSq[i].toFloat()) * invOut)
        val dIn = min(1f, sqrt(innerSq[i].toFloat()) * invIn)
        val o = i * 4
        rgba[o] = (dOut * 255f).roundToInt().coerceIn(0, 255).toByte()
        rgba[o + 1] = (dIn * 255f).roundToInt().coerceIn(0, 255).toByte()
        rgba[o + 2] = 0
        rgba[o + 3] = rgba[o + 1]
    }
    return rgba
}

internal const val FX_VERTEX_SHADER = """#version 300 es
precision highp float;
layout(location = 0) in vec2 aPos;
uniform float uFlipY;
out vec2 vUv;
void main() {
  vUv = aPos * 0.5 + 0.5;
  if (uFlipY > 0.5) {
    vUv.y = 1.0 - vUv.y;
  }
  gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

private const val FX_COMMON_GLSL = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uTex;
uniform sampler2D uSdf;
uniform float uLoopT;
uniform float uIntensity;
uniform float uScale;
uniform vec3 uColorA;
uniform vec3 uColorB;

const float PI = 3.14159265359;
const float TAU = 6.28318530718;
const float R_OUT = 96.0;
const float R_IN = 64.0;

float hash11(float p) {
  p = fract(p * 0.1031);
  p *= p + 33.33;
  p *= p + p;
  return fract(p);
}

float hash21(vec2 p) {
  vec3 p3 = fract(vec3(p.xyx) * 0.1031);
  p3 += dot(p3, p3.yzx + 33.33);
  return fract((p3.x + p3.y) * p3.z);
}

float vnoise(vec2 p) {
  vec2 i = floor(p);
  vec2 f = fract(p);
  vec2 u = f * f * (3.0 - 2.0 * f);
  float a = hash21(i);
  float b = hash21(i + vec2(1.0, 0.0));
  float c = hash21(i + vec2(0.0, 1.0));
  float d = hash21(i + vec2(1.0, 1.0));
  return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float fbm(vec2 p) {
  float v = 0.0;
  float a = 0.5;
  mat2 rot = mat2(0.8, 0.6, -0.6, 0.8);
  for (int i = 0; i < 5; i++) {
    v += a * vnoise(p);
    p = rot * p * 2.03 + vec2(17.1, 31.7);
    a *= 0.5;
  }
  return v;
}

float loopFbm(vec2 p, vec2 vel, float loopT) {
  float p0 = fract(loopT);
  float p1 = fract(loopT + 0.5);
  float w0 = 1.0 - abs(2.0 * p0 - 1.0);
  float w1 = 1.0 - w0;
  float n0 = fbm(p + vel * p0);
  float n1 = fbm(p + vel * p1 + vec2(37.2, 19.4));
  return n0 * w0 + n1 * w1;
}

vec4 sampleSticker(vec2 uv) {
  if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) return vec4(0.0);
  vec4 p = texture(uTex, uv);
  if (p.a < 1e-4) return vec4(0.0);
  return vec4(clamp(p.rgb / p.a, 0.0, 1.0), p.a);
}

vec4 sampleSdf(vec2 uv) {
  if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) return vec4(1.0, 0.0, 0.0, 0.0);
  return texture(uSdf, uv);
}

vec4 over(vec4 src, vec4 dst) {
  float outA = src.a + dst.a * (1.0 - src.a);
  if (outA < 1e-5) return vec4(0.0);
  vec3 outRgb = (src.rgb * src.a + dst.rgb * dst.a * (1.0 - src.a)) / outA;
  return vec4(outRgb, outA);
}

vec3 rainbowSpectrum(float x) {
  return 0.52 + 0.48 * cos(TAU * (x + vec3(0.0, 0.33, 0.67)));
}

float sdHeart(vec2 p) {
  p.y = -p.y + 0.48;
  p.x = abs(p.x);
  if (p.y + p.x > 1.0) {
    return sqrt(dot(p - vec2(0.25, 0.75), p - vec2(0.25, 0.75))) - sqrt(2.0) / 4.0;
  }
  vec2 a = p - vec2(0.0, 1.0);
  vec2 b = p - 0.5 * max(p.x + p.y, 0.0);
  return sqrt(min(dot(a, a), dot(b, b))) * sign(p.x - p.y);
}
"""

private const val SHADER_NONE = """
void main() {
  fragColor = sampleSticker(vUv);
}
"""

private const val SHADER_HELLFIRE = """
void main() {
  vec2 uv = vUv;
  vec4 sdf = sampleSdf(uv);
  float dOutPx = sdf.r * R_OUT;
  float dInPx = sdf.g * R_IN;

  float haze = loopFbm(uv * vec2(12.0, 16.0), vec2(0.0, 3.2), uLoopT) - 0.5;
  vec2 heatUv = uv + vec2(haze, haze * 0.5) * 0.005 * uIntensity * smoothstep(20.0, 0.0, dInPx);
  vec4 base = sampleSticker(heatUv);

  float reach = 42.0 * uScale * (0.62 + 0.62 * uIntensity);
  vec2 fCoord = uv * vec2(8.0, 5.4) * (1.25 / max(uScale, 0.45));
  float n1 = loopFbm(fCoord, vec2(0.0, 3.8), uLoopT);
  float n2 = loopFbm(fCoord * 2.15 + vec2(n1 * 1.4, -n1 * 0.95), vec2(0.22, 6.2), uLoopT);

  vec2 warpedUv = uv + vec2((n1 - 0.5) * 0.058 * uScale, (n2 * 0.105 + 0.028) * uScale);
  float warpedOut = sampleSdf(warpedUv).r * R_OUT;

  float flameDist = mix(dOutPx, warpedOut, 0.74);
  float flameMask = 1.0 - smoothstep(0.0, reach, flameDist - (n2 - 0.34) * reach * 0.88);
  float flameDensity = clamp(flameMask * (0.58 + 0.95 * n2) * uIntensity, 0.0, 1.4);

  vec3 cSmoke = uColorB * 0.5;
  vec3 cMid = uColorA;
  vec3 cHot = vec3(1.0, 0.92, 0.42);
  vec3 cCore = vec3(1.0, 0.99, 0.92);

  vec3 fireCol = mix(cSmoke, cMid, smoothstep(0.08, 0.40, flameDensity));
  fireCol = mix(fireCol, cHot, smoothstep(0.40, 0.76, flameDensity));
  fireCol = mix(fireCol, cCore, smoothstep(0.76, 1.12, flameDensity));
  float fireA = smoothstep(0.06, 0.34, flameDensity);

  float sparkAcc = 0.0;
  float outsideOnly = smoothstep(3.0, 12.0, dOutPx);
  if (outsideOnly > 0.01) {
    for (int i = 0; i < 16; i++) {
      float fi = float(i);
      float s1 = hash11(fi * 17.3 + 1.1);
      float s2 = hash11(fi * 31.9 + 5.4);
      float s3 = hash11(fi * 53.7 + 2.9);
      float ph = fract(uLoopT + s1);
      float sideX = mix(0.16, 0.84, s2);
      float driftX = sin(ph * TAU + fi * 1.7) * 0.025 + (s3 - 0.5) * 0.08 * ph;
      vec2 ep = vec2(sideX + driftX, mix(0.68, 0.04, ph));
      float envProx = 1.0 - smoothstep(18.0, 86.0, sampleSdf(ep + vec2(0.0, 0.14)).r * R_OUT);
      vec2 delta = uv - ep;
      vec2 streak = vec2(delta.x * 1.9, delta.y * 0.42);
      float life = sin(ph * PI) * (1.0 - smoothstep(0.65, 1.0, ph));
      float sz = mix(0.0055, 0.0022, ph) * uScale;
      sparkAcc += smoothstep(sz, sz * 0.12, length(streak)) * life * envProx;
    }
  }
  sparkAcc *= outsideOnly;

  float innerRim = smoothstep(15.0, 0.0, dInPx) * base.a;
  float flicker = 0.84 + 0.16 * sin(uLoopT * TAU * 3.0 + n1 * 6.0);
  base.rgb += mix(cMid, cHot, 0.45) * innerRim * 0.52 * uIntensity * flicker;

  vec4 composed = over(base, vec4(fireCol, fireA * 0.96));
  float edgeLick = smoothstep(0.72, 1.2, flameDensity) * smoothstep(7.0, 0.0, dInPx) * 0.34;
  composed.rgb += fireCol * edgeLick + mix(cHot, cCore, 0.6) * sparkAcc * 1.65 * uIntensity;
  composed.a = clamp(composed.a + sparkAcc * 0.92 * uIntensity, 0.0, 1.0);
  fragColor = composed;
}
"""

private const val SHADER_LOVE_HEARTS = """
void main() {
  vec2 uv = vUv;
  vec4 base = sampleSticker(uv);
  vec4 sdf = sampleSdf(uv);
  float dOutPx = sdf.r * R_OUT;
  float tau = uLoopT * TAU;

  float softAura = exp(-dOutPx / (32.0 * uScale)) * (0.28 + 0.08 * sin(tau)) * uIntensity;
  vec4 composed = over(base, vec4(mix(uColorA, uColorB, 0.35), softAura));

  vec4 heartAcc = vec4(0.0);
  for (int i = 0; i < 14; i++) {
    float fi = float(i);
    float s1 = hash11(fi * 17.7 + 3.1);
    float s2 = hash11(fi * 39.3 + 7.4);
    float s3 = hash11(fi * 63.1 + 1.5);
    float ph = fract(uLoopT + s1);

    float side = mod(fi, 2.0) < 0.5 ? mix(0.11, 0.34, s2) : mix(0.66, 0.89, s2);
    float sway = sin(ph * TAU + fi * 1.9) * 0.032;
    vec2 pos = vec2(side + sway, mix(0.84, 0.10, ph));

    float life = smoothstep(0.0, 0.16, ph) * (1.0 - smoothstep(0.74, 1.0, ph));
    float pop = smoothstep(0.0, 0.14, ph) * (1.0 + 0.18 * sin(min(ph * 6.0, 1.0) * PI));
    float sz = mix(0.032, 0.056, s3) * uScale * pop * (0.85 + 0.2 * life);
    float rot = sin(ph * TAU + fi) * 0.24;

    float c = cos(rot), s = sin(rot);
    vec2 p = (mat2(c, -s, s, c) * (uv - pos)) / max(sz, 1e-4);
    float d = sdHeart(p);

    if (d < 0.25) {
      float fill = smoothstep(0.04, -0.04, d);
      float glow = exp(-max(0.0, d) * 6.0) * 0.35 * life;
      vec3 hCol = mix(uColorB, uColorA, smoothstep(0.35, -0.45, p.y) * 0.85 + 0.15 * s3);
      float spec = smoothstep(0.22, 0.03, length(p - vec2(-0.24, -0.18))) * 0.72;
      hCol += vec3(1.0, 0.96, 0.98) * spec;
      float a = clamp((fill + glow) * life * uIntensity, 0.0, 1.0);
      heartAcc = over(vec4(hCol, a), heartAcc);
    }
  }

  fragColor = over(heartAcc, composed);
}
"""

private const val SHADER_SPARKLE_GLINT = """
vec2 kiraStar(vec2 p, float r, float rot) {
  float c = cos(rot), s = sin(rot);
  p = mat2(c, -s, s, c) * p;
  vec2 ap = abs(p) / max(r, 1e-4);
  float astroid = pow(max(ap.x, 1e-5), 0.50) + pow(max(ap.y, 1e-5), 0.50);
  float core = smoothstep(1.02, 0.72, astroid);
  float needleX = smoothstep(0.075, 0.0, ap.y) * smoothstep(1.58, 0.22, ap.x);
  float needleY = smoothstep(0.075, 0.0, ap.x) * smoothstep(1.58, 0.22, ap.y);
  float shape = clamp(max(core, max(needleX, needleY) * 0.85), 0.0, 1.0);
  float halo = smoothstep(1.55, 0.72, astroid) * 0.55 + exp(-length(ap) * 2.5) * 0.45;
  return vec2(shape, halo);
}

void main() {
  vec2 uv = vUv;
  vec4 fg = sampleSticker(uv);
  vec4 sdf = sampleSdf(uv);
  float dOutPx = sdf.r * R_OUT;
  float tau = uLoopT * TAU;

  float sweepT = fract(uLoopT);
  float sweepPos = mix(-0.75, 1.05, smoothstep(0.08, 0.72, sweepT));
  float diag = (uv.x * 0.74 + uv.y * 0.67) - sweepPos;
  float wideBlade = smoothstep(0.070, 0.042, abs(diag)) * 0.44;
  float thinBlade = smoothstep(0.020, 0.009, abs(diag + 0.092)) * 0.60;
  vec3 tintMix = mix(uColorA, uColorB, 0.5 + 0.5 * sin(uv.x * 4.0 - uv.y * 4.0 + tau));
  vec3 shineTint = mix(vec3(1.0), tintMix, 0.22);
  fg.rgb += shineTint * (wideBlade + thinBlade) * uIntensity * fg.a;

  float airyGlow = exp(-dOutPx / (22.0 * uScale)) * 0.24 * uIntensity * smoothstep(0.0, 6.0, dOutPx);
  vec4 outCol = over(fg, vec4(tintMix, airyGlow));

  vec3 starRgb = vec3(0.0);
  float starA = 0.0;

  vec4 stars[10];
  stars[0] = vec4(0.31, 0.19, 0.072, 0.05);
  stars[1] = vec4(0.72, 0.26, 0.058, 0.48);
  stars[2] = vec4(0.23, 0.55, 0.048, 0.76);
  stars[3] = vec4(0.74, 0.67, 0.060, 0.25);
  stars[4] = vec4(0.33, 0.75, 0.036, 0.61);
  stars[5] = vec4(0.55, 0.13, 0.036, 0.88);
  stars[6] = vec4(0.20, 0.36, 0.024, 0.33);
  stars[7] = vec4(0.79, 0.47, 0.026, 0.92);
  stars[8] = vec4(0.64, 0.16, 0.022, 0.17);
  stars[9] = vec4(0.26, 0.68, 0.022, 0.55);

  for (int i = 0; i < 10; i++) {
    vec2 pos = stars[i].xy;
    float baseR = stars[i].z * uScale;
    float ph = fract(uLoopT + stars[i].w);
    float pop = sin(ph * PI);
    float env = pow(max(pop, 1e-4), 1.65);
    float r = baseR * (0.18 + 0.95 * env);
    float rot = (ph - 0.5) * 0.55;
    vec2 ks = kiraStar(uv - pos, r, rot);
    float core = ks.x;
    float halo = ks.y * env;
    vec3 sTint = mix(uColorA, uColorB, fract(stars[i].w * 3.1));
    vec3 sCol = sTint * halo * 1.15 + mix(sTint, vec3(1.0, 0.99, 0.97), 0.90) * core * 1.45;
    float a = clamp((core + halo * 0.65) * env * uIntensity, 0.0, 1.0);
    starRgb += sCol * env * uIntensity;
    starA = max(starA, a);
  }

  outCol.rgb += starRgb;
  outCol.a = clamp(outCol.a + starA * 0.96, 0.0, 1.0);
  fragColor = outCol;
}
"""

private const val SHADER_BALATRO_FOIL = """
void main() {
  float tau = uLoopT * TAU;
  vec2 c = vUv - 0.5;
  float sway = sin(tau) * 0.042 * uIntensity;
  float cs = cos(sway), sn = sin(sway);
  vec2 uv = mat2(cs, -sn, sn, cs) * c + 0.5;

  vec4 fg = sampleSticker(uv);
  if (fg.a < 0.001) {
    fragColor = vec4(0.0);
    return;
  }

  vec2 p = (uv - 0.5) * (3.2 * uScale);
  vec2 tilt = vec2(cos(tau) * 0.58, sin(tau) * 0.42);
  float rad = length(p);

  float w1 = sin(p.x * 2.5 + sin(p.y * 2.2 + tau) + tilt.x * 1.8);
  float w2 = cos(p.y * 2.8 - cos(p.x * 2.3 - tau) + tilt.y * 1.8);
  float swirl = sin(rad * 4.0 - tau * 2.0 + w1 + w2);

  float huePhase = swirl * 0.36 + 0.14 * sin(p.x * 1.4 - p.y * 1.3) + uLoopT + dot(tilt, vec2(0.18, 0.15));
  vec3 poly = rainbowSpectrum(huePhase);
  vec3 foilCol = mix(poly, mix(uColorA, uColorB, 0.5 + 0.5 * swirl), 0.34);

  float liquidSheen = pow(max(1e-4, 0.5 + 0.5 * sin(swirl * PI + tau)), 5.0) * 0.42;

  vec3 outRgb = fg.rgb * mix(vec3(1.0), foilCol * 1.50, 0.62 * clamp(uIntensity, 0.0, 1.35));
  outRgb += mix(foilCol, vec3(1.0), 0.35) * liquidSheen * uIntensity;

  fragColor = vec4(outRgb, fg.a);
}
"""

private const val SHADER_GLITCH_VHS = """
void main() {
  vec2 uv = vUv;
  float tau = uLoopT * TAU;

  float burst = pow(max(1e-4, sin(tau) * 0.5 + 0.5), 4.0)
              + pow(max(1e-4, sin(tau * 3.0 + 1.2) * 0.5 + 0.5), 10.0) * 0.85;
  float power = (0.18 + burst * 1.15) * uIntensity;

  float tick = floor(uLoopT * 16.0);
  float bandY = floor(uv.y * (14.0 * uScale));
  float bandRnd = hash21(vec2(bandY, tick));
  float tearGate = step(1.0 - clamp(power * 0.55, 0.08, 0.72), bandRnd);
  float shiftX = (hash21(vec2(bandY + 31.0, tick)) - 0.5) * 0.14 * power * tearGate;

  float trackY = fract(uLoopT);
  float trackBand = exp(-pow((uv.y - trackY) * 18.0, 2.0));
  shiftX += sin(uv.y * 140.0 + tau * 4.0) * 0.016 * trackBand * power;

  vec2 gUv = uv + vec2(shiftX, 0.0);
  float chroma = (0.012 + 0.022 * burst + 0.015 * trackBand) * uIntensity * uScale;
  vec4 cR = sampleSticker(gUv + vec2(chroma, 0.0));
  vec4 cG = sampleSticker(gUv);
  vec4 cB = sampleSticker(gUv - vec2(chroma, 0.0));

  float a = max(cG.a, max(cR.a, cB.a) * 0.85);
  vec3 rgb = vec3(
    mix(cG.r, cR.r, 0.85) + uColorA.r * max(0.0, cR.a - cG.a) * 0.85,
    cG.g,
    mix(cG.b, cB.b, 0.85) + uColorB.b * max(0.0, cB.a - cG.a) * 0.85
  );

  float scan = 0.88 + 0.12 * sin(uv.y * 320.0);
  float snow = (hash21(vec2(floor(uv.x * 240.0), floor(uv.y * 240.0) + tick * 19.0)) - 0.5) * 0.22 * trackBand * power;
  rgb = rgb * scan + snow;
  rgb = mix(rgb, mix(uColorA, uColorB, bandRnd), tearGate * 0.28 * burst * uIntensity);

  fragColor = vec4(clamp(rgb, 0.0, 1.25), a);
}
"""

private const val SHADER_ACID_MELT = """
void main() {
  vec2 uv = vUv;
  float tau = uLoopT * TAU;

  float meltMask = smoothstep(0.24, 0.88, uv.y);
  float wave1 = sin(uv.x * 16.0 + tau) * 0.5 + 0.5;
  float wave2 = sin(uv.x * 31.0 - tau * 2.0 + 1.7) * 0.5 + 0.5;
  float swirl = loopFbm(vec2(uv.x * 5.0 * uScale, uv.y * 3.0), vec2(0.0, -2.0), uLoopT);

  float pullDown = (wave1 * 0.075 + wave2 * 0.045 + swirl * 0.095) * meltMask * uIntensity * uScale;
  float wiggleX = sin(uv.y * 22.0 - tau * 2.0 + swirl * 5.0) * 0.022 * meltMask * uIntensity;

  vec2 mUv = uv - vec2(wiggleX, pullDown);
  vec4 base = sampleSticker(mUv);

  float oilPhase = swirl * 2.4 + pullDown * 14.0 + uLoopT;
  vec3 oil = rainbowSpectrum(oilPhase);
  float sheen = smoothstep(0.015, 0.11, pullDown) * 0.58 * uIntensity;

  float ridge = pow(max(1e-4, sin(uv.x * 31.0 - tau * 2.0 + 1.7)), 6.0) * meltMask * base.a;
  base.rgb = mix(base.rgb, mix(base.rgb * 0.55 + oil * 0.65, oil, 0.42), sheen);
  base.rgb += vec3(1.0) * ridge * 0.48 * uIntensity;

  fragColor = base;
}
"""

private const val SHADER_INTENSIFIES = """
void main() {
  float tau = uLoopT * TAU;
  float tick = floor(uLoopT * 24.0);
  vec2 jitter = vec2(
    hash11(tick * 17.3 + 2.1) - 0.5,
    hash11(tick * 31.7 + 9.4) - 0.5
  ) * 0.055 * uIntensity * uScale;

  float prevTick = mod(tick + 23.0, 24.0);
  vec2 prevJitter = vec2(
    hash11(prevTick * 17.3 + 2.1) - 0.5,
    hash11(prevTick * 31.7 + 9.4) - 0.5
  ) * 0.055 * uIntensity * uScale;

  float zoom = 1.0 / (1.0 + 0.09 * uIntensity * (0.65 + 0.35 * sin(tau * 2.0)));
  vec2 center = vec2(0.5, 0.48);
  vec2 baseUv = (vUv - center) * zoom + center;

  vec4 acc = vec4(0.0);
  for (int i = 0; i < 5; i++) {
    float f = float(i) / 4.0;
    vec2 off = mix(prevJitter, jitter, f);
    vec4 s = sampleSticker(baseUv + off);
    acc += vec4(s.rgb * s.a, s.a);
  }
  acc /= 5.0;
  vec3 rgb = acc.a > 1e-4 ? acc.rgb / acc.a : vec3(0.0);

  fragColor = vec4(rgb, acc.a);
}
"""

private const val SHADER_SAD_RAIN = """
float smin(float a, float b, float k) {
  float h = clamp(0.5 + 0.5 * (b - a) / max(k, 1e-4), 0.0, 1.0);
  return mix(b, a, h) - k * h * (1.0 - h);
}

float sdCloud(vec2 p, float tau) {
  p.y -= sin(tau) * 0.007;
  float d = length((p - vec2(0.50, 0.192)) * vec2(0.68, 1.38)) - 0.086;
  d = smin(d, length(p - vec2(0.32, 0.196 + sin(tau + 1.1) * 0.004)) - 0.066, 0.040);
  d = smin(d, length(p - vec2(0.68, 0.193 + sin(tau + 2.4) * 0.004)) - 0.065, 0.040);
  d = smin(d, length(p - vec2(0.41, 0.148 + sin(tau + 0.6) * 0.005)) - 0.076, 0.038);
  d = smin(d, length(p - vec2(0.56, 0.136 + sin(tau + 3.2) * 0.005)) - 0.084, 0.040);
  d = smin(d, length(p - vec2(0.66, 0.162 + sin(tau + 4.5) * 0.004)) - 0.055, 0.034);
  d = smin(d, length(p - vec2(0.27, 0.176 + sin(tau + 5.1) * 0.004)) - 0.043, 0.030);
  return d;
}

float rainStreak(vec2 uv, vec2 head, float len, float halfW, float slant) {
  vec2 d = uv - head;
  vec2 dir = normalize(vec2(slant, 1.0));
  vec2 perp = vec2(-dir.y, dir.x);
  float along = dot(d, dir);
  float across = abs(dot(d, perp));
  if (along > 0.010 || along < -len) return 0.0;
  float t = clamp(-along / max(len, 1e-4), 0.0, 1.0);
  float width = halfW * mix(1.20, 0.16, pow(t, 0.72));
  float headCap = smoothstep(halfW * 1.4, 0.0, along);
  float body = smoothstep(width, width * 0.18, across) * (1.0 - smoothstep(0.56, 1.0, t));
  return body * headCap;
}

float findTopHitY(float xStart, float yStart, float slant) {
  float y = yStart;
  for (int s = 0; s < 7; s++) {
    float x = xStart + (y - yStart) * slant;
    float dPx = sampleSdf(vec2(x, y)).r * R_OUT;
    if (dPx < 2.2) return y;
    y += max((dPx / 512.0) * 0.85, 0.014);
    if (y > 0.90) return 1.05;
  }
  return 1.05;
}

vec2 splashBurst(vec2 uv, vec2 hitP, float st, float seed, float sc) {
  float fade = smoothstep(0.0, 0.10, st) * (1.0 - smoothstep(0.52, 1.0, st));
  if (fade < 0.005) return vec2(0.0);
  float rim = 0.0;
  float core = 0.0;

  float popEnv = 1.0 - smoothstep(0.0, 0.45, st);
  if (popEnv > 0.01) {
    vec2 dp = (uv - (hitP + vec2(0.0, -0.002))) / vec2(mix(0.005, 0.020, st) * sc, 0.0055 * sc);
    float ring = smoothstep(0.55, 0.10, abs(length(dp) - 0.78)) * popEnv;
    rim = max(rim, ring * 0.85);
    core = max(core, ring * 0.75);
  }

  for (int k = 0; k < 3; k++) {
    float fk = float(k);
    float sA = hash11(seed * 37.1 + fk * 19.3);
    float sB = hash11(seed * 61.7 + fk * 41.9);
    float dir = k == 0 ? -1.0 : (k == 1 ? 1.0 : (sA > 0.5 ? 0.35 : -0.35));
    float vx = dir * mix(0.016, 0.032, sA) * sc;
    float vy = mix(0.032, 0.056, sB) * sc;
    vec2 bp = hitP + vec2(vx * st, -vy * st + 0.062 * sc * st * st);
    float r = mix(0.0046, 0.0020, st) * sc * (k == 2 ? 0.78 : 1.0);
    float d = length(uv - bp);
    rim = max(rim, smoothstep(r * 1.65, r * 0.55, d) * fade);
    core = max(core, smoothstep(r * 0.95, r * 0.20, d) * fade);
  }
  return vec2(rim, core);
}

void main() {
  vec2 uv = vUv;
  float tau = uLoopT * TAU;

  float sigh = sin(tau) * 0.005 * uIntensity;
  vec2 subjUv = uv - vec2(0.0, sigh);
  vec4 base = sampleSticker(subjUv);
  vec4 sdf = sampleSdf(subjUv);
  float dOutPx = sdf.r * R_OUT;
  float dInPx = sdf.g * R_IN;

  vec2 eps = vec2(0.0045, 0.0);
  float gx = sampleSdf(subjUv + eps.xy).r - sampleSdf(subjUv - eps.xy).r;
  float gy = sampleSdf(subjUv + eps.yx).r - sampleSdf(subjUv - eps.yx).r;
  vec2 grad = normalize(vec2(gx, gy) + vec2(0.0, -1e-4));
  float topFacing = smoothstep(-0.20, -0.78, grad.y);

  if (base.a > 0.001) {
    float luma = dot(base.rgb, vec3(0.299, 0.587, 0.114));
    float bwVal = mix(luma, smoothstep(0.03, 0.97, luma), 0.56);
    vec3 bwCol = vec3(bwVal) * mix(vec3(0.94, 0.96, 1.01), vec3(1.0), smoothstep(0.15, 0.85, bwVal));
    bwCol = mix(base.rgb, bwCol, clamp(0.96 * uIntensity, 0.0, 1.0));
    float underShadow = smoothstep(0.52, 0.24, uv.y) * smoothstep(0.18, 0.36, uv.x) * (1.0 - smoothstep(0.64, 0.82, uv.x));
    bwCol *= 1.0 - underShadow * 0.15 * uIntensity;
    float wetRim = smoothstep(10.0, 0.0, dInPx) * topFacing * 0.28 * uIntensity;
    bwCol += mix(uColorA, vec3(0.96, 0.98, 1.0), 0.75) * wetRim;
    base.rgb = clamp(bwCol, 0.0, 1.15);
  }

  float colMask = smoothstep(0.18, 0.28, uv.x) * (1.0 - smoothstep(0.72, 0.82, uv.x));
  float vertMask = smoothstep(0.19, 0.25, uv.y) * (1.0 - smoothstep(0.84, 0.96, uv.y));
  float curtainMask = colMask * vertMask;

  float mistNoise = loopFbm(uv * vec2(7.0, 4.5), vec2(0.35, -3.4), uLoopT);
  float backMist = curtainMask * (0.11 + 0.12 * mistNoise) * uIntensity;
  float backRain = 0.0;
  float slant = -0.06;
  if (curtainMask > 0.01) {
    for (int i = 0; i < 10; i++) {
      float fi = float(i);
      float s1 = hash11(fi * 19.7 + 4.2);
      float s2 = hash11(fi * 43.1 + 1.8);
      float s3 = hash11(fi * 71.3 + 9.1);
      float ph = fract(uLoopT * 2.0 + s1);
      float yHead = mix(0.21, 0.95, ph);
      float xHead = mix(0.24, 0.76, s2) + (yHead - 0.21) * slant;
      backRain += rainStreak(uv, vec2(xHead, yHead), mix(0.055, 0.095, s3) * uScale, 0.0022 * uScale, slant) * (0.55 + 0.4 * s3);
    }
  }
  vec3 backCol = mix(uColorB, uColorA, 0.55);
  vec4 behind = vec4(mix(backCol, vec3(0.85, 0.93, 1.0), clamp(backRain * 0.65, 0.0, 1.0)), clamp((backMist + backRain * 0.42) * uIntensity, 0.0, 0.82));
  float sadAura = exp(-dOutPx / (26.0 * uScale)) * 0.18 * uIntensity;
  behind = over(behind, vec4(uColorB * 1.15, sadAura));
  vec4 composed = over(base, behind);

  float dropRim = 0.0;
  float dropCore = 0.0;
  float splashRim = 0.0;
  float splashCore = 0.0;
  float yStart = 0.21;
  float yEnd = 0.96;
  float span = yEnd - yStart;

  if (uv.x > 0.14 && uv.x < 0.86 && uv.y > 0.18 && uv.y < 0.97) {
    for (int i = 0; i < 16; i++) {
      float fi = float(i);
      float s1 = hash11(fi * 23.3 + 11.7);
      float s2 = hash11(fi * 51.9 + 3.4);
      float s3 = hash11(fi * 83.1 + 6.8);
      float xStart = mix(0.24, 0.76, s2);
      float xAtUv = xStart + (uv.y - yStart) * slant;
      if (abs(uv.x - xAtUv) > 0.068 * uScale) continue;

      float ph = fract(uLoopT * 2.0 + s1);
      float yHead = yStart + ph * span;
      float len = mix(0.052, 0.090, s3) * uScale;

      bool isFrontPass = mod(fi, 4.0) < 0.5;
      float hitY = isFrontPass ? 1.05 : findTopHitY(xStart, yStart, slant);

      if (yHead < hitY + len * 0.35 && uv.y <= hitY + 0.005) {
        float xHead = xStart + (yHead - yStart) * slant;
        float fade = smoothstep(0.0, 0.07, ph) * (1.0 - smoothstep(0.86, 1.0, ph));
        float r = rainStreak(uv, vec2(xHead, yHead), len, 0.0050 * uScale, slant) * fade;
        float c = rainStreak(uv, vec2(xHead, yHead), len * 0.92, 0.0022 * uScale, slant) * fade;
        dropRim = max(dropRim, r);
        dropCore = max(dropCore, c);
      }

      if (!isFrontPass && hitY < 0.88) {
        float hitPh = clamp((hitY - yStart) / span, 0.0, 0.99);
        float sinceHit = fract(ph - hitPh);
        if (sinceHit < 0.28) {
          vec2 hitP = vec2(xStart + (hitY - yStart) * slant, hitY - sigh);
          vec2 sb = splashBurst(uv, hitP, sinceHit / 0.28, fi + 3.7, uScale);
          splashRim = max(splashRim, sb.x);
          splashCore = max(splashCore, sb.y);
        }
      }
    }
  }

  vec3 streakCol = mix(mix(uColorB * 0.92, uColorA, 0.60), vec3(0.95, 0.99, 1.0), clamp(max(dropCore, splashCore) * 1.12, 0.0, 1.0));
  float rainA = clamp((dropRim * 0.62 + dropCore * 0.84) * curtainMask * uIntensity, 0.0, 0.95);
  float splashA = clamp((splashRim * 0.55 + splashCore * 0.88) * uIntensity, 0.0, 0.95);
  composed = over(vec4(streakCol, max(rainA, splashA)), composed);

  float cTurb = loopFbm(uv * vec2(10.5, 13.5), vec2(0.55, 0.10), uLoopT);
  float dCloud = sdCloud(uv, tau) + (cTurb - 0.5) * 0.013 * uScale;

  float dCloudBelow = sdCloud(uv - vec2(0.0, 0.020), tau);
  float cloudShadow = smoothstep(0.042, -0.014, dCloudBelow) * smoothstep(0.16, 0.24, uv.y) * 0.30;
  composed = over(vec4(uColorB * 0.35, cloudShadow * uIntensity), composed);

  if (dCloud < 0.028) {
    float cloudA = smoothstep(0.009, -0.009, dCloud);
    float cloudSoftEdge = smoothstep(0.022, -0.006, dCloud) * 0.25;
    float heightT = clamp((uv.y - 0.075) / 0.165, 0.0, 1.0);
    float billow = loopFbm(uv * vec2(14.0, 16.0) + vec2(0.0, 2.0), vec2(0.45, 0.0), uLoopT);

    vec3 cTop = mix(uColorA, vec3(0.92, 0.96, 1.0), 0.54);
    vec3 cMid = mix(uColorB, uColorA, 0.45);
    vec3 cBelly = uColorB * 0.56;

    float lit = clamp((1.0 - heightT) * 0.78 + (billow - 0.42) * 0.52 + (0.52 - uv.x) * 0.35, 0.0, 1.0);
    vec3 cCol = mix(cBelly, cMid, smoothstep(0.12, 0.56, lit));
    cCol = mix(cCol, cTop, smoothstep(0.54, 0.94, lit));
    float rim = smoothstep(-0.026, 0.004, dCloud) * (1.0 - heightT) * 0.42;
    cCol += vec3(0.88, 0.94, 1.0) * rim;

    float finalCloudA = clamp(max(cloudA, cloudSoftEdge) * min(1.0, 0.94 + 0.06 * uIntensity), 0.0, 1.0);
    composed = over(vec4(clamp(cCol, 0.0, 1.25), finalCloudA), composed);
  }

  fragColor = composed;
}
"""
