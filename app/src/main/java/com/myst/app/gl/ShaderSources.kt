package com.myst.app.gl

/**
 * GLSL ES 3.00 shaders for Relative Color Phase lock-in heterodyne demodulation.
 * FBO textures hold top-down camera data (t=0 top, t=1 bottom); Pass 4 flips Y for screen output.
 */
object ShaderSources {

    const val QUAD_VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPos;
out vec2 vUv;

void main() {
    vUv = aPos * 0.5 + 0.5;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

    const val ROTATE_COPY_FRAGMENT_SHADER = """#version 300 es
precision highp float;

in vec2 vUv;
uniform sampler2D uSensorTex;
uniform int uRotationDeg;

out vec4 fragColor;

void main() {
    vec2 sensorUv;
    if (uRotationDeg == 90) {
        sensorUv = vec2(vUv.y, 1.0 - vUv.x);
    } else if (uRotationDeg == 180) {
        sensorUv = vec2(1.0 - vUv.x, 1.0 - vUv.y);
    } else if (uRotationDeg == 270) {
        sensorUv = vec2(1.0 - vUv.y, vUv.x);
    } else {
        sensorUv = vUv;
    }
    fragColor = vec4(texture(uSensorTex, sensorUv).rgb, 1.0);
}
"""

    const val GAUSSIAN_BLUR_FRAGMENT_SHADER = """#version 300 es
precision highp float;

in vec2 vUv;
uniform sampler2D uTex;
uniform vec2 uTexelStep;   // (1/srcW, 0) for horizontal or (0, 1/srcH) for vertical
uniform int uTapCount;     // 1 center + symmetric linear pairs (<= 9)
uniform float uOffsets[9]; // offsets in source pixels
uniform float uWeights[9]; // normalized Gaussian weights
uniform int uLinearize;    // 1 = convert sRGB sample to linear (pow 2.2), 0 = passthrough

out vec4 fragColor;

void main() {
    vec4 c0 = texture(uTex, vUv);
    if (uLinearize == 1) {
        c0.rgb = pow(max(c0.rgb, vec3(0.0)), vec3(2.2));
    }
    vec4 acc = c0 * uWeights[0];

    for (int i = 1; i < uTapCount; i++) {
        vec2 off = uTexelStep * uOffsets[i];
        vec4 s1 = texture(uTex, clamp(vUv + off, vec2(0.0), vec2(1.0)));
        vec4 s2 = texture(uTex, clamp(vUv - off, vec2(0.0), vec2(1.0)));
        if (uLinearize == 1) {
            s1.rgb = pow(max(s1.rgb, vec3(0.0)), vec3(2.2));
            s2.rgb = pow(max(s2.rgb, vec3(0.0)), vec3(2.2));
        }
        acc += (s1 + s2) * uWeights[i];
    }

    fragColor = acc;
}
"""

    const val HETERODYNE_MIX_FRAGMENT_SHADER = """#version 300 es
precision highp float;

in vec2 vUv;
uniform sampler2D uRawTex;
uniform sampler2D uLowPassTex;
uniform vec2 uCarrierRefY; // shared 45 deg vector in cycles per frame
uniform vec2 uCarrierCb;   // 105 deg Blue vector in cycles per frame
uniform vec2 uCarrierCr;   // 165 deg Blue vector in cycles per frame
uniform int uBiasMode;     // 0 = RGBA16F signed, 1 = RGBA8 biased (+0.5)

layout(location = 0) out vec4 outRG;
layout(location = 1) out vec4 outB;

void main() {
    vec3 raw = pow(max(texture(uRawTex, vUv).rgb, vec3(0.0)), vec3(2.2));
    vec3 lowPass = texture(uLowPassTex, vUv).rgb;
    vec3 hp = raw - lowPass;

    float twoPi = 6.28318530718;
    float pRefY = twoPi * dot(uCarrierRefY, vUv);
    vec2 oscRefY = vec2(cos(pRefY), -sin(pRefY));

    vec2 zRef = hp.r * oscRefY;
    vec2 zY = hp.g * oscRefY;

    float pCb = twoPi * dot(uCarrierCb, vUv);
    float pCr = twoPi * dot(uCarrierCr, vUv);
    vec2 zCb = hp.b * vec2(cos(pCb), -sin(pCb));
    vec2 zCr = hp.b * vec2(cos(pCr), -sin(pCr));

    if (uBiasMode == 1) {
        outRG = clamp(vec4(zRef, zY) + 0.5, 0.0, 1.0);
        outB = clamp(vec4(zCb, zCr) + 0.5, 0.0, 1.0);
    } else {
        outRG = vec4(zRef, zY);
        outB = vec4(zCb, zCr);
    }
}
"""

    const val RECONSTRUCT_FRAGMENT_SHADER = """#version 300 es
precision highp float;

in vec2 vUv;
uniform sampler2D uRawTex;
uniform sampler2D uMixedRG;
uniform sampler2D uMixedB;
uniform float uGain;       // Phase contrast multiplier (default ~1.15)
uniform int uDisplayMode;  // 0 = Decoded, 1 = Split, 2 = Raw
uniform float uSplitPos;
uniform int uBiasMode;
uniform vec2 uViewportScale;

out vec4 fragColor;

void main() {
    vec2 screenUv = vec2(vUv.x, 1.0 - vUv.y);
    vec2 sampleUv = clamp((screenUv - 0.5) * uViewportScale + 0.5, vec2(0.0), vec2(1.0));

    vec3 raw = texture(uRawTex, sampleUv).rgb;
    if (uDisplayMode == 2) {
        fragColor = vec4(raw, 1.0);
        return;
    }

    vec4 rg = texture(uMixedRG, sampleUv);
    vec4 cbcr = texture(uMixedB, sampleUv);
    if (uBiasMode == 1) {
        rg -= 0.5;
        cbcr -= 0.5;
    }

    vec2 zRef = rg.xy;
    vec2 zY = rg.zw;
    vec2 zCb = cbcr.xy;
    vec2 zCr = cbcr.zw;

    // zRel = zY * conj(zRef) cancels hand shift, zoom, and perspective phase drift
    vec2 zRel = vec2(
        zY.x * zRef.x + zY.y * zRef.y,
        zY.y * zRef.x - zY.x * zRef.y
    );
    float safeX = (abs(zRel.x) < 1e-6 && abs(zRel.y) < 1e-6) ? 1e-6 : zRel.x;
    float phiY = atan(zRel.y, safeX);

    float refMag = length(zRef);
    float yMag = length(zY);
    float signalGate = smoothstep(0.015, 0.05, min(refMag, yMag));

    // +/- 60 deg swing => 2 * pi / 3 = 2.0943951 rad full scale
    float y = clamp(0.5 + (phiY / 2.0943951) * uGain, 0.0, 1.0) * signalGate;

    float refNorm = max(refMag, 0.02);
    float ampCb = clamp(2.0 * length(zCb) / refNorm, 0.0, 1.0);
    float ampCr = clamp(2.0 * length(zCr) / refNorm, 0.0, 1.0);

    float chromaGate = smoothstep(0.0, 0.06, y) * signalGate;
    float cbD = ampCb - 0.5;
    float crD = ampCr - 0.5;
    float cb = sign(cbD) * pow(max(abs(cbD) * 2.0, 1e-5), 1.5384615) * 0.5 * chromaGate;
    float cr = sign(crD) * pow(max(abs(crD) * 2.0, 1e-5), 1.5384615) * 0.5 * chromaGate;

    vec3 decoded = clamp(vec3(
        y + 1.402 * cr,
        y - 0.344136 * cb - 0.714136 * cr,
        y + 1.772 * cb
    ), 0.0, 1.0);

    if (uDisplayMode == 1) {
        float dist = abs(screenUv.x - uSplitPos);
        if (dist < 0.003) {
            fragColor = vec4(0.15, 0.92, 0.98, 1.0);
        } else if (screenUv.x < uSplitPos) {
            fragColor = vec4(decoded, 1.0);
        } else {
            fragColor = vec4(raw, 1.0);
        }
    } else {
        fragColor = vec4(decoded, 1.0);
    }
}
"""
}
