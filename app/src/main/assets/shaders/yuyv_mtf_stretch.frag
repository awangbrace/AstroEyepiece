#version 300 es
// OpenGL ES 3.0 Fragment Shader for Android UVC Astronomy Electronic Eyepiece (v1.2.2)
// Supports:
//   - Geometric transform: Pinch-to-Zoom, Pan, Horizontal/Vertical Flip, 90-deg Rotation
//   - 3 Input Modes: 0 = YUYV RGBA8, 1 = LiveStack RGBA16F, 2 = NV21 (R8 Y + RG8 VU)
//   - Digital White Balance + MTF Non-linear Histogram Stretch
//   - OLED Night Vision Red Mode + True Circular Screen-Space Reticle Overlay

precision highp float;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uTexture;      // Mode 0: YUYV RGBA8 | Mode 1: RGBA16F | Mode 2: Y plane (R8)
uniform sampler2D uUvTexture;    // Mode 2: interleaved VU plane (RG8, r=V, g=U)
uniform int   uInputMode;        // 0 = YUYV, 1 = Linear RGB/RGBA, 2 = NV21
uniform vec2  uImageSize;        // Sensor pixel dimensions (width, height)
uniform vec2  uViewportSize;     // Screen viewport pixel dimensions (width, height)

// Geometric view transform
uniform vec2  uAspectScale;      // Fit-center aspect ratio correction (prevents horizontal stretch)
uniform float uZoom;             // 1.0 .. 8.0
uniform vec2  uPan;              // Normalized pan offset in [-0.5, 0.5]
uniform vec2  uFlip;             // (1.0 or -1.0) for (flipH, flipV)
uniform int   uRotationSteps;    // 0 = 0 deg, 1 = 90 deg, 2 = 180 deg, 3 = 270 deg

// Color & MTF Histogram Stretch
uniform vec3  uWhiteBalance;
uniform float uBlackPoint;
uniform float uMidtones;
uniform float uWhitePoint;
uniform int   uStretchEnabled;

// Display aids
uniform int   uNightVisionMode;
uniform int   uShowReticle;
uniform vec2  uReticleCenter;

float mtfChannel(float x, float m) {
    float xc = clamp(x, 0.0, 1.0);
    if (xc <= 0.0) return 0.0;
    if (xc >= 1.0) return 1.0;
    float mc = clamp(m, 0.0005, 0.9995);
    return ((mc - 1.0) * xc) / ((2.0 * mc - 1.0) * xc - mc);
}

vec3 yuvFullRangeToRgb(float y, float u, float v) {
    float r = y + 1.40200 * v;
    float g = y - 0.34414 * u - 0.71414 * v;
    float b = y + 1.77200 * u;
    return clamp(vec3(r, g, b), 0.0, 1.0);
}

vec3 sampleYUYV(vec2 uv) {
    float px = floor(clamp(uv.x, 0.0, 0.999999) * uImageSize.x);
    float pairIndex = floor(px * 0.5);
    bool isOddPixel = (mod(px, 2.0) >= 0.5);

    float packedWidth = uImageSize.x * 0.5;
    vec2 packedUV = vec2((pairIndex + 0.5) / packedWidth, uv.y);

    vec4 yuyv = texture(uTexture, packedUV);
    float y = isOddPixel ? yuyv.b : yuyv.r;
    float u = yuyv.g - 0.5;
    float v = yuyv.a - 0.5;
    return yuvFullRangeToRgb(y, u, v);
}

vec3 sampleNV21(vec2 uv) {
    float y = texture(uTexture, uv).r;
    vec2 vu = texture(uUvTexture, uv).rg;
    float v = vu.r - 0.5;
    float u = vu.g - 0.5;
    return yuvFullRangeToRgb(y, u, v);
}

vec2 transformUV(vec2 uv) {
    // 1. Center around (0, 0), preserve true sensor aspect ratio, then apply zoom and pan
    vec2 centered = ((uv - vec2(0.5)) * uAspectScale) / max(uZoom, 1.0) - uPan;

    // 2. Apply 90-degree step rotation
    vec2 rot = centered;
    if (uRotationSteps == 1) {
        rot = vec2(-centered.y, centered.x);
    } else if (uRotationSteps == 2) {
        rot = vec2(-centered.x, -centered.y);
    } else if (uRotationSteps == 3) {
        rot = vec2(centered.y, -centered.x);
    }

    // 3. Apply horizontal / vertical flip
    rot *= uFlip;
    return rot + vec2(0.5);
}

vec3 applyReticle(vec3 color, vec2 uv) {
    vec2 vp = max(uViewportSize, vec2(1.0));
    vec2 pixelPos = uv * vp;
    vec2 centerPos = uReticleCenter * vp;
    vec2 delta = abs(pixelPos - centerPos);
    float dist = length(pixelPos - centerPos);

    float minDim = min(vp.x, vp.y);
    float lineHalf = max(1.1, minDim * 0.0014);
    float ringHalf = max(1.25, minDim * 0.0016);
    float centerGap = max(14.0, minDim * 0.022);
    float ring1Radius = minDim * 0.11;
    float ring2Radius = minDim * 0.28;

    bool onHLine = (delta.y < lineHalf) && (delta.x > centerGap);
    bool onVLine = (delta.x < lineHalf) && (delta.y > centerGap);
    bool onRing1 = abs(dist - ring1Radius) < ringHalf;
    bool onRing2 = abs(dist - ring2Radius) < ringHalf;

    if (onHLine || onVLine || onRing1 || onRing2) {
        vec3 reticleColor = (uNightVisionMode == 1)
            ? vec3(0.95, 0.10, 0.10)
            : vec3(0.0, 0.95, 0.40);
        return mix(color, reticleColor, 0.70);
    }
    return color;
}

void main() {
    vec2 sampleUv = transformUV(vTexCoord);
    vec3 rgb = vec3(0.0);

    if (sampleUv.x >= 0.0 && sampleUv.x <= 1.0 && sampleUv.y >= 0.0 && sampleUv.y <= 1.0) {
        if (uInputMode == 0) {
            rgb = sampleYUYV(sampleUv);
        } else if (uInputMode == 2) {
            rgb = sampleNV21(sampleUv);
        } else {
            rgb = texture(uTexture, sampleUv).rgb;
        }

        rgb = clamp(rgb * uWhiteBalance, 0.0, 1.0);

        if (uStretchEnabled == 1) {
            float denom = max(uWhitePoint - uBlackPoint, 1e-5);
            vec3 normalized = clamp((rgb - vec3(uBlackPoint)) / denom, 0.0, 1.0);
            rgb = vec3(
                mtfChannel(normalized.r, uMidtones),
                mtfChannel(normalized.g, uMidtones),
                mtfChannel(normalized.b, uMidtones)
            );
        }

        if (uNightVisionMode == 1) {
            float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
            rgb = vec3(luma, 0.0, 0.0);
        }
    }

    // Reticle always stays centered and circular in screen space
    if (uShowReticle == 1) {
        rgb = applyReticle(rgb, vTexCoord);
    }

    fragColor = vec4(rgb, 1.0);
}
